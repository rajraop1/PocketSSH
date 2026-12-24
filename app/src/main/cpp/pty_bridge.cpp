#include <jni.h>

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/resource.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <exception>
#include <memory>
#include <mutex>
#include <new>
#include <string>
#include <thread>
#include <unordered_map>
#include <utility>
#include <vector>

namespace {

constexpr int kStillRunning = INT_MIN;
constexpr std::size_t kIoBufferSize = 16 * 1024;
constexpr std::chrono::milliseconds kHangupGrace{150};
constexpr std::chrono::milliseconds kTerminateGrace{350};
constexpr std::chrono::milliseconds kWaitStep{10};
constexpr rlim_t kMaximumOpenFiles = 256;
constexpr rlim_t kMaximumProcesses = 64;

// Stable Java/JNI flags. These deliberately do not expose bionic's termios bit values.
constexpr jint kOutputPostProcessing = 1 << 0;
constexpr jint kOutputMapNewlineToCrLf = 1 << 1;
constexpr jint kOutputMapCarriageReturnToNewline = 1 << 2;
constexpr jint kOutputDiscardCarriageReturnAtColumnZero = 1 << 3;
constexpr jint kOutputNewlinePerformsCarriageReturn = 1 << 4;
constexpr jint kOutputMapLowercaseToUppercase = 1 << 5;
constexpr jint kKnownOutputModeFlags =
        kOutputPostProcessing
        | kOutputMapNewlineToCrLf
        | kOutputMapCarriageReturnToNewline
        | kOutputDiscardCarriageReturnAtColumnZero
        | kOutputNewlinePerformsCarriageReturn
        | kOutputMapLowercaseToUppercase;

struct ChildResourceLimits final {
    rlimit core{};
    rlimit open_files{};
#ifdef RLIMIT_NPROC
    rlimit processes{};
    bool has_process_limit = false;
#endif
};

class ScopedFd final {
public:
    explicit ScopedFd(int descriptor = -1) noexcept : descriptor_(descriptor) {
    }

    ~ScopedFd() {
        reset();
    }

    ScopedFd(const ScopedFd&) = delete;
    ScopedFd& operator=(const ScopedFd&) = delete;

    ScopedFd(ScopedFd&& other) noexcept : descriptor_(other.release()) {
    }

    ScopedFd& operator=(ScopedFd&& other) noexcept {
        if (this != &other) {
            reset(other.release());
        }
        return *this;
    }

    int get() const noexcept {
        return descriptor_;
    }

    int release() noexcept {
        int result = descriptor_;
        descriptor_ = -1;
        return result;
    }

    void reset(int descriptor = -1) noexcept {
        if (descriptor_ >= 0) {
            while (close(descriptor_) < 0 && errno == EINTR) {
            }
        }
        descriptor_ = descriptor;
    }

private:
    int descriptor_;
};

void Throw(JNIEnv* environment, const char* class_name, const std::string& message) {
    if (environment->ExceptionCheck()) {
        return;
    }
    jclass exception_class = environment->FindClass(class_name);
    if (exception_class != nullptr) {
        environment->ThrowNew(exception_class, message.c_str());
        environment->DeleteLocalRef(exception_class);
    }
}

void ThrowIo(JNIEnv* environment, const std::string& message) {
    Throw(environment, "java/io/IOException", message);
}

std::string ErrnoMessage(const char* operation, int error_number) {
    return std::string(operation) + " failed (errno " + std::to_string(error_number) + ")";
}

bool AppendUtf8CodePoint(std::uint32_t code_point, std::string* output) {
    if (code_point == 0 || code_point > 0x10ffffU
            || (code_point >= 0xd800U && code_point <= 0xdfffU)) {
        return false;
    }
    if (code_point <= 0x7fU) {
        output->push_back(static_cast<char>(code_point));
    } else if (code_point <= 0x7ffU) {
        output->push_back(static_cast<char>(0xc0U | (code_point >> 6U)));
        output->push_back(static_cast<char>(0x80U | (code_point & 0x3fU)));
    } else if (code_point <= 0xffffU) {
        output->push_back(static_cast<char>(0xe0U | (code_point >> 12U)));
        output->push_back(static_cast<char>(0x80U | ((code_point >> 6U) & 0x3fU)));
        output->push_back(static_cast<char>(0x80U | (code_point & 0x3fU)));
    } else {
        output->push_back(static_cast<char>(0xf0U | (code_point >> 18U)));
        output->push_back(static_cast<char>(0x80U | ((code_point >> 12U) & 0x3fU)));
        output->push_back(static_cast<char>(0x80U | ((code_point >> 6U) & 0x3fU)));
        output->push_back(static_cast<char>(0x80U | (code_point & 0x3fU)));
    }
    return true;
}

bool JStringToUtf8(JNIEnv* environment, jstring value, std::string* output) {
    if (value == nullptr) {
        Throw(environment, "java/lang/NullPointerException", "native string is null");
        return false;
    }

    const jsize length = environment->GetStringLength(value);
    const jchar* characters = environment->GetStringChars(value, nullptr);
    if (characters == nullptr) {
        return false;
    }

    output->clear();
    output->reserve(static_cast<std::size_t>(length));
    bool valid = true;
    for (jsize index = 0; index < length; ++index) {
        std::uint32_t code_point = characters[index];
        if (code_point >= 0xd800U && code_point <= 0xdbffU) {
            if (++index >= length) {
                valid = false;
                break;
            }
            const std::uint32_t low = characters[index];
            if (low < 0xdc00U || low > 0xdfffU) {
                valid = false;
                break;
            }
            code_point = 0x10000U + ((code_point - 0xd800U) << 10U) + (low - 0xdc00U);
        } else if (code_point >= 0xdc00U && code_point <= 0xdfffU) {
            valid = false;
            break;
        }
        if (!AppendUtf8CodePoint(code_point, output)) {
            valid = false;
            break;
        }
    }
    environment->ReleaseStringChars(value, characters);

    if (!valid) {
        Throw(environment, "java/lang/IllegalArgumentException",
              "native strings must be valid Unicode and must not contain NUL");
    }
    return valid;
}

bool ReadStringArray(
        JNIEnv* environment,
        jobjectArray values,
        bool require_non_empty,
        std::vector<std::string>* output) {
    if (values == nullptr) {
        Throw(environment, "java/lang/NullPointerException", "native string array is null");
        return false;
    }
    const jsize count = environment->GetArrayLength(values);
    if (require_non_empty && count == 0) {
        Throw(environment, "java/lang/IllegalArgumentException", "argument array is empty");
        return false;
    }
    output->clear();
    output->reserve(static_cast<std::size_t>(count));
    for (jsize index = 0; index < count; ++index) {
        auto value = static_cast<jstring>(environment->GetObjectArrayElement(values, index));
        if (environment->ExceptionCheck()) {
            return false;
        }
        std::string converted;
        const bool success = JStringToUtf8(environment, value, &converted);
        environment->DeleteLocalRef(value);
        if (!success) {
            return false;
        }
        output->push_back(std::move(converted));
    }
    return true;
}

std::vector<char*> MutablePointers(std::vector<std::string>* values) {
    std::vector<char*> result;
    result.reserve(values->size() + 1U);
    for (std::string& value : *values) {
        result.push_back(value.data());
    }
    result.push_back(nullptr);
    return result;
}

bool SetNonBlocking(int descriptor) {
    int flags;
    do {
        flags = fcntl(descriptor, F_GETFL);
    } while (flags < 0 && errno == EINTR);
    if (flags < 0) {
        return false;
    }
    int result;
    do {
        result = fcntl(descriptor, F_SETFL, flags | O_NONBLOCK);
    } while (result < 0 && errno == EINTR);
    return result == 0;
}

bool ConfigureTerminal(int descriptor, int rows, int columns, jint output_mode_flags) {
    termios settings{};
    if (tcgetattr(descriptor, &settings) < 0) {
        return false;
    }

    settings.c_iflag |= BRKINT | ICRNL | IXON;
    settings.c_iflag &= static_cast<tcflag_t>(~(IGNBRK | IGNCR | INLCR | ISTRIP | IXOFF));
#ifdef IUTF8
    settings.c_iflag |= IUTF8;
#endif
    // PTY slaves can inherit implementation-defined output flags. Clear every SSH-exposed
    // newline/carriage-return transformation first, then apply exactly what the client asked
    // for. In particular, OPOST+ONLCR is what turns a program's LF into terminal CR-LF and
    // prevents the familiar stair-step output where each line begins at the previous column.
    settings.c_oflag &= static_cast<tcflag_t>(~(OPOST | ONLCR | OCRNL | ONOCR | ONLRET));
#ifdef OLCUC
    settings.c_oflag &= static_cast<tcflag_t>(~OLCUC);
#endif
    if ((output_mode_flags & kOutputPostProcessing) != 0) {
        settings.c_oflag |= OPOST;
    }
    if ((output_mode_flags & kOutputMapNewlineToCrLf) != 0) {
        settings.c_oflag |= ONLCR;
    }
    if ((output_mode_flags & kOutputMapCarriageReturnToNewline) != 0) {
        settings.c_oflag |= OCRNL;
    }
    if ((output_mode_flags & kOutputDiscardCarriageReturnAtColumnZero) != 0) {
        settings.c_oflag |= ONOCR;
    }
    if ((output_mode_flags & kOutputNewlinePerformsCarriageReturn) != 0) {
        settings.c_oflag |= ONLRET;
    }
#ifdef OLCUC
    if ((output_mode_flags & kOutputMapLowercaseToUppercase) != 0) {
        settings.c_oflag |= OLCUC;
    }
#endif
    settings.c_cflag &= static_cast<tcflag_t>(~(CSIZE | PARENB | CSTOPB));
    settings.c_cflag |= CS8 | CREAD;
    settings.c_lflag |= ECHO | ECHOE | ECHOK | ICANON | IEXTEN | ISIG;
    settings.c_cc[VINTR] = 3;
    settings.c_cc[VQUIT] = 28;
    settings.c_cc[VERASE] = 127;
    settings.c_cc[VKILL] = 21;
    settings.c_cc[VEOF] = 4;
    settings.c_cc[VSTART] = 17;
    settings.c_cc[VSTOP] = 19;
    settings.c_cc[VSUSP] = 26;
    if (tcsetattr(descriptor, TCSANOW, &settings) < 0) {
        return false;
    }

    winsize size{};
    size.ws_row = static_cast<unsigned short>(rows);
    size.ws_col = static_cast<unsigned short>(columns);
    return ioctl(descriptor, TIOCSWINSZ, &size) == 0;
}

bool PrepareLimit(int resource, rlim_t requested, rlimit* output) {
    rlimit current{};
    if (getrlimit(resource, &current) < 0) {
        return false;
    }
    output->rlim_max = current.rlim_max == RLIM_INFINITY
            ? requested
            : std::min(current.rlim_max, requested);
    output->rlim_cur = current.rlim_cur == RLIM_INFINITY
            ? output->rlim_max
            : std::min(current.rlim_cur, output->rlim_max);
    return true;
}

bool PrepareChildResourceLimits(ChildResourceLimits* limits) {
    if (!PrepareLimit(RLIMIT_CORE, 0, &limits->core)
            || !PrepareLimit(RLIMIT_NOFILE, kMaximumOpenFiles, &limits->open_files)) {
        return false;
    }
#ifdef RLIMIT_NPROC
    limits->has_process_limit = PrepareLimit(
            RLIMIT_NPROC, kMaximumProcesses, &limits->processes);
#endif
    return true;
}

bool ApplyChildResourceLimits(const ChildResourceLimits& limits) {
    if (setrlimit(RLIMIT_CORE, &limits.core) < 0
            || setrlimit(RLIMIT_NOFILE, &limits.open_files) < 0) {
        return false;
    }
#ifdef RLIMIT_NPROC
    if (limits.has_process_limit && setrlimit(RLIMIT_NPROC, &limits.processes) < 0
            && errno != EINVAL && errno != ENOSYS) {
        return false;
    }
#endif
    return true;
}

void ResetChildSignals() {
    constexpr std::array<int, 11> signals = {
            SIGHUP, SIGINT, SIGQUIT, SIGPIPE, SIGCHLD, SIGTERM,
            SIGTSTP, SIGTTIN, SIGTTOU, SIGCONT, SIGWINCH};
    sigset_t empty_set;
    sigemptyset(&empty_set);
    sigprocmask(SIG_SETMASK, &empty_set, nullptr);

    struct sigaction action {};
    action.sa_handler = SIG_DFL;
    sigemptyset(&action.sa_mask);
    for (int signal_number : signals) {
        sigaction(signal_number, &action, nullptr);
    }
}

[[noreturn]] void ChildFailure(const char* message, std::size_t length, int status) {
    std::size_t written = 0;
    while (written < length) {
        const ssize_t count = write(STDERR_FILENO, message + written, length - written);
        if (count > 0) {
            written += static_cast<std::size_t>(count);
        } else if (count < 0 && errno == EINTR) {
            continue;
        } else {
            break;
        }
    }
    _exit(status);
}

int NormalizedExitStatus(int status) {
    if (WIFEXITED(status)) {
        return WEXITSTATUS(status);
    }
    if (WIFSIGNALED(status)) {
        return 128 + WTERMSIG(status);
    }
    return 255;
}

class PtyProcess final {
public:
    PtyProcess(int master, int wake_read, int wake_write, pid_t process_id) noexcept
        : master_(master),
          wake_read_(wake_read),
          wake_write_(wake_write),
          process_id_(process_id) {
    }

    ~PtyProcess() {
        ShutdownAndReap();
        CloseDescriptor(master_);
        CloseDescriptor(wake_read_);
        CloseDescriptor(wake_write_);
    }

    PtyProcess(const PtyProcess&) = delete;
    PtyProcess& operator=(const PtyProcess&) = delete;

    ssize_t Read(void* buffer, std::size_t length, int* error_number) {
        std::lock_guard<std::mutex> lock(read_mutex_);
        for (;;) {
            if (closed_.load(std::memory_order_acquire)) {
                return 0;
            }
            pollfd descriptors[2] = {
                    {master_, POLLIN | POLLHUP | POLLERR, 0},
                    {wake_read_, POLLIN | POLLHUP | POLLERR, 0}};
            int poll_result;
            do {
                poll_result = poll(descriptors, 2, -1);
            } while (poll_result < 0 && errno == EINTR);
            if (poll_result < 0) {
                *error_number = errno;
                return -1;
            }
            if ((descriptors[1].revents & (POLLIN | POLLHUP | POLLERR)) != 0
                    && closed_.load(std::memory_order_acquire)) {
                return 0;
            }
            if ((descriptors[0].revents & (POLLIN | POLLHUP | POLLERR)) == 0) {
                continue;
            }

            ssize_t count;
            do {
                count = read(master_, buffer, length);
            } while (count < 0 && errno == EINTR);
            if (count >= 0) {
                return count;
            }
            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                continue;
            }
            if (errno == EIO) {
                return 0;
            }
            *error_number = errno;
            return -1;
        }
    }

    bool Write(const void* buffer, std::size_t length, int* error_number) {
        std::lock_guard<std::mutex> lock(write_mutex_);
        const auto* bytes = static_cast<const std::uint8_t*>(buffer);
        std::size_t offset = 0;
        while (offset < length) {
            if (closed_.load(std::memory_order_acquire)) {
                *error_number = ECANCELED;
                return false;
            }
            ssize_t count;
            do {
                count = write(master_, bytes + offset, length - offset);
            } while (count < 0 && errno == EINTR);
            if (count > 0) {
                offset += static_cast<std::size_t>(count);
                continue;
            }
            if (count < 0 && errno != EAGAIN && errno != EWOULDBLOCK) {
                *error_number = errno;
                return false;
            }

            pollfd descriptors[2] = {
                    {master_, POLLOUT | POLLHUP | POLLERR, 0},
                    {wake_read_, POLLIN | POLLHUP | POLLERR, 0}};
            int poll_result;
            do {
                poll_result = poll(descriptors, 2, -1);
            } while (poll_result < 0 && errno == EINTR);
            if (poll_result < 0) {
                *error_number = errno;
                return false;
            }
            if ((descriptors[1].revents & (POLLIN | POLLHUP | POLLERR)) != 0
                    && closed_.load(std::memory_order_acquire)) {
                *error_number = ECANCELED;
                return false;
            }
        }
        return true;
    }

    bool Resize(int rows, int columns, int* error_number) const {
        winsize size{};
        size.ws_row = static_cast<unsigned short>(rows);
        size.ws_col = static_cast<unsigned short>(columns);
        if (ioctl(master_, TIOCSWINSZ, &size) < 0) {
            *error_number = errno;
            return false;
        }
        return true;
    }

    bool SignalForeground(int signal_number, int* error_number) const {
        pid_t group = tcgetpgrp(master_);
        if (group > 1 && getsid(group) == process_id_) {
            if (kill(-group, signal_number) == 0 || errno == ESRCH) {
                return true;
            }
            *error_number = errno;
            return false;
        }
        return SignalLauncherGroup(signal_number, error_number);
    }

    int Wait(bool blocking, int* error_number) {
        for (;;) {
            {
                std::lock_guard<std::mutex> lock(wait_mutex_);
                if (waited_) {
                    return exit_status_;
                }
                int raw_status = 0;
                pid_t result;
                do {
                    result = waitpid(process_id_, &raw_status, WNOHANG);
                } while (result < 0 && errno == EINTR);
                if (result > 0) {
                    waited_ = true;
                    exit_status_ = NormalizedExitStatus(raw_status);
                    return exit_status_;
                }
                if (result < 0) {
                    if (errno == ECHILD) {
                        waited_ = true;
                        exit_status_ = 255;
                        return exit_status_;
                    }
                    *error_number = errno;
                    return kStillRunning;
                }
            }
            if (!blocking) {
                return kStillRunning;
            }
            std::this_thread::sleep_for(kWaitStep);
        }
    }

    void ShutdownAndReap() noexcept {
        if (shutdown_started_.exchange(true, std::memory_order_acq_rel)) {
            return;
        }
        closed_.store(true, std::memory_order_release);
        WakeBlockedIo();

        int ignored_error = 0;
        if (Wait(false, &ignored_error) == kStillRunning) {
            SignalForShutdown(SIGHUP);
            if (!WaitForDuration(kHangupGrace)) {
                SignalForShutdown(SIGTERM);
                if (!WaitForDuration(kTerminateGrace)) {
                    SignalForShutdown(SIGKILL);
                }
            }
        }
        Wait(true, &ignored_error);
    }

private:
    static void CloseDescriptor(int descriptor) noexcept {
        if (descriptor >= 0) {
            while (close(descriptor) < 0 && errno == EINTR) {
            }
        }
    }

    void WakeBlockedIo() const noexcept {
        const std::uint8_t marker = 1;
        ssize_t result;
        do {
            result = write(wake_write_, &marker, sizeof(marker));
        } while (result < 0 && errno == EINTR);
    }

    bool SignalLauncherGroup(int signal_number, int* error_number) const {
        if (kill(-process_id_, signal_number) == 0) {
            return true;
        }
        int group_error = errno;
        if (group_error == ESRCH && kill(process_id_, signal_number) == 0) {
            return true;
        }
        *error_number = errno == 0 ? group_error : errno;
        return false;
    }

    void SignalForShutdown(int signal_number) const noexcept {
        int ignored_error = 0;
        SignalForeground(signal_number, &ignored_error);
        SignalLauncherGroup(signal_number, &ignored_error);
    }

    bool WaitForDuration(std::chrono::milliseconds duration) noexcept {
        const auto deadline = std::chrono::steady_clock::now() + duration;
        int ignored_error = 0;
        do {
            if (Wait(false, &ignored_error) != kStillRunning) {
                return true;
            }
            std::this_thread::sleep_for(kWaitStep);
        } while (std::chrono::steady_clock::now() < deadline);
        return Wait(false, &ignored_error) != kStillRunning;
    }

    const int master_;
    const int wake_read_;
    const int wake_write_;
    const pid_t process_id_;
    std::atomic<bool> closed_{false};
    std::atomic<bool> shutdown_started_{false};
    std::mutex read_mutex_;
    std::mutex write_mutex_;
    std::mutex wait_mutex_;
    bool waited_ = false;
    int exit_status_ = kStillRunning;
};

std::mutex registry_mutex;
std::unordered_map<jlong, std::shared_ptr<PtyProcess>> registry;
std::atomic<jlong> next_handle{1};

std::shared_ptr<PtyProcess> FindProcess(JNIEnv* environment, jlong handle) {
    if (handle <= 0) {
        ThrowIo(environment, "PTY process is closed");
        return nullptr;
    }
    std::lock_guard<std::mutex> lock(registry_mutex);
    auto iterator = registry.find(handle);
    if (iterator == registry.end()) {
        ThrowIo(environment, "PTY process is closed");
        return nullptr;
    }
    return iterator->second;
}

jlong RegisterProcess(std::shared_ptr<PtyProcess> process) {
    for (;;) {
        jlong handle = next_handle.fetch_add(1, std::memory_order_relaxed);
        if (handle <= 0) {
            next_handle.store(1, std::memory_order_relaxed);
            continue;
        }
        std::lock_guard<std::mutex> lock(registry_mutex);
        if (registry.emplace(handle, process).second) {
            return handle;
        }
    }
}

bool CheckArrayBounds(
        JNIEnv* environment, jbyteArray buffer, jint offset, jint length) {
    if (buffer == nullptr) {
        Throw(environment, "java/lang/NullPointerException", "buffer is null");
        return false;
    }
    const jsize size = environment->GetArrayLength(buffer);
    if (offset < 0 || length < 0 || offset > size - length) {
        Throw(environment, "java/lang/IndexOutOfBoundsException", "invalid buffer range");
        return false;
    }
    return true;
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_pocketssh_app_nativeprocess_NativePtyBridge_nativeSpawn(
        JNIEnv* environment,
        jclass,
        jobjectArray argument_array,
        jobjectArray environment_array,
        jstring working_directory_value,
        jint rows,
        jint columns,
        jint output_mode_flags) {
    try {
        if (rows < 1 || rows > USHRT_MAX || columns < 1 || columns > USHRT_MAX) {
            Throw(environment, "java/lang/IllegalArgumentException", "invalid terminal size");
            return 0;
        }
        if ((output_mode_flags & ~kKnownOutputModeFlags) != 0) {
            Throw(environment, "java/lang/IllegalArgumentException", "invalid terminal modes");
            return 0;
        }

        std::vector<std::string> arguments;
        std::vector<std::string> child_environment;
        std::string working_directory;
        if (!ReadStringArray(environment, argument_array, true, &arguments)
                || !ReadStringArray(environment, environment_array, false, &child_environment)
                || !JStringToUtf8(environment, working_directory_value, &working_directory)) {
            return 0;
        }
        if (arguments[0].empty() || arguments[0][0] != '/' || working_directory.empty()
                || working_directory[0] != '/') {
            Throw(environment, "java/lang/IllegalArgumentException",
                  "executable and working directory must be absolute paths");
            return 0;
        }

        std::vector<char*> argument_pointers = MutablePointers(&arguments);
        std::vector<char*> environment_pointers = MutablePointers(&child_environment);

        ScopedFd master(posix_openpt(O_RDWR | O_NOCTTY | O_CLOEXEC));
        if (master.get() < 0) {
            ThrowIo(environment, ErrnoMessage("posix_openpt", errno));
            return 0;
        }
        if (grantpt(master.get()) < 0 || unlockpt(master.get()) < 0) {
            ThrowIo(environment, ErrnoMessage("initializing PTY", errno));
            return 0;
        }

        char slave_name[PATH_MAX]{};
        int pts_result = ptsname_r(master.get(), slave_name, sizeof(slave_name));
        if (pts_result != 0) {
            ThrowIo(environment, ErrnoMessage("ptsname_r", pts_result));
            return 0;
        }
        ScopedFd slave(open(slave_name, O_RDWR | O_NOCTTY | O_CLOEXEC));
        if (slave.get() < 0) {
            ThrowIo(environment, ErrnoMessage("opening PTY slave", errno));
            return 0;
        }
        if (!ConfigureTerminal(slave.get(), rows, columns, output_mode_flags)) {
            ThrowIo(environment, ErrnoMessage("configuring PTY", errno));
            return 0;
        }
        if (!SetNonBlocking(master.get())) {
            ThrowIo(environment, ErrnoMessage("configuring PTY master", errno));
            return 0;
        }

        int wake_descriptors[2] = {-1, -1};
        if (pipe2(wake_descriptors, O_CLOEXEC | O_NONBLOCK) < 0) {
            ThrowIo(environment, ErrnoMessage("creating PTY wake pipe", errno));
            return 0;
        }
        ScopedFd wake_read(wake_descriptors[0]);
        ScopedFd wake_write(wake_descriptors[1]);

        rlimit descriptor_limit{};
        unsigned long maximum_descriptor = 65'536UL;
        if (getrlimit(RLIMIT_NOFILE, &descriptor_limit) == 0
                && descriptor_limit.rlim_cur != RLIM_INFINITY) {
            maximum_descriptor = std::min<unsigned long>(
                    descriptor_limit.rlim_cur, static_cast<unsigned long>(INT_MAX));
        }
        ChildResourceLimits child_limits{};
        if (!PrepareChildResourceLimits(&child_limits)) {
            ThrowIo(environment, ErrnoMessage("preparing child resource limits", errno));
            return 0;
        }
        const pid_t parent_process = getpid();
        const pid_t child_process = fork();
        if (child_process < 0) {
            ThrowIo(environment, ErrnoMessage("fork", errno));
            return 0;
        }
        if (child_process == 0) {
            if (setsid() < 0 || ioctl(slave.get(), TIOCSCTTY, 0) < 0) {
                constexpr char message[] = "pocketssh: could not create terminal session\n";
                ChildFailure(message, sizeof(message) - 1U, 126);
            }
            if (dup2(slave.get(), STDIN_FILENO) < 0
                    || dup2(slave.get(), STDOUT_FILENO) < 0
                    || dup2(slave.get(), STDERR_FILENO) < 0) {
                constexpr char message[] = "pocketssh: could not connect terminal streams\n";
                ChildFailure(message, sizeof(message) - 1U, 126);
            }
            if (chdir(working_directory.c_str()) < 0) {
                constexpr char message[] = "pocketssh: working directory is unavailable\n";
                ChildFailure(message, sizeof(message) - 1U, 126);
            }

            ResetChildSignals();
            prctl(PR_SET_PDEATHSIG, SIGHUP);
            if (getppid() != parent_process) {
                _exit(126);
            }
            for (unsigned long descriptor = 3; descriptor < maximum_descriptor; ++descriptor) {
                close(static_cast<int>(descriptor));
            }
            if (!ApplyChildResourceLimits(child_limits)) {
                constexpr char message[] = "pocketssh: could not apply resource limits\n";
                ChildFailure(message, sizeof(message) - 1U, 126);
            }
            execve(
                    argument_pointers[0],
                    argument_pointers.data(),
                    environment_pointers.data());
            constexpr char message[] = "pocketssh: executable could not be started\n";
            ChildFailure(message, sizeof(message) - 1U, 127);
        }

        slave.reset();
        std::shared_ptr<PtyProcess> process;
        try {
            process = std::make_shared<PtyProcess>(
                    master.get(), wake_read.get(), wake_write.get(), child_process);
        } catch (...) {
            kill(-child_process, SIGKILL);
            kill(child_process, SIGKILL);
            int ignored_status = 0;
            while (waitpid(child_process, &ignored_status, 0) < 0 && errno == EINTR) {
            }
            throw;
        }
        master.release();
        wake_read.release();
        wake_write.release();
        return RegisterProcess(std::move(process));
    } catch (const std::bad_alloc&) {
        Throw(environment, "java/lang/OutOfMemoryError", "native PTY allocation failed");
        return 0;
    } catch (const std::exception& exception) {
        ThrowIo(environment, std::string("native PTY failure: ") + exception.what());
        return 0;
    } catch (...) {
        ThrowIo(environment, "unknown native PTY failure");
        return 0;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_pocketssh_app_nativeprocess_NativePtyBridge_nativeRead(
        JNIEnv* environment,
        jclass,
        jlong handle,
        jbyteArray buffer,
        jint offset,
        jint length) {
    if (!CheckArrayBounds(environment, buffer, offset, length)) {
        return -1;
    }
    if (length == 0) {
        return 0;
    }
    std::shared_ptr<PtyProcess> process = FindProcess(environment, handle);
    if (process == nullptr) {
        return -1;
    }

    std::array<std::uint8_t, kIoBufferSize> native_buffer{};
    const std::size_t requested = std::min<std::size_t>(
            static_cast<std::size_t>(length), native_buffer.size());
    int error_number = 0;
    const ssize_t count = process->Read(native_buffer.data(), requested, &error_number);
    if (count < 0) {
        ThrowIo(environment, ErrnoMessage("reading PTY", error_number));
        return -1;
    }
    if (count > 0) {
        environment->SetByteArrayRegion(
                buffer,
                offset,
                static_cast<jsize>(count),
                reinterpret_cast<const jbyte*>(native_buffer.data()));
        if (environment->ExceptionCheck()) {
            return -1;
        }
    }
    return static_cast<jint>(count);
}

extern "C" JNIEXPORT void JNICALL
Java_com_pocketssh_app_nativeprocess_NativePtyBridge_nativeWrite(
        JNIEnv* environment,
        jclass,
        jlong handle,
        jbyteArray buffer,
        jint offset,
        jint length) {
    if (!CheckArrayBounds(environment, buffer, offset, length) || length == 0) {
        return;
    }
    std::shared_ptr<PtyProcess> process = FindProcess(environment, handle);
    if (process == nullptr) {
        return;
    }

    std::array<std::uint8_t, kIoBufferSize> native_buffer{};
    jint position = offset;
    jint remaining = length;
    while (remaining > 0) {
        const jint count = std::min<jint>(
                remaining, static_cast<jint>(native_buffer.size()));
        environment->GetByteArrayRegion(
                buffer,
                position,
                count,
                reinterpret_cast<jbyte*>(native_buffer.data()));
        if (environment->ExceptionCheck()) {
            return;
        }
        int error_number = 0;
        if (!process->Write(native_buffer.data(), static_cast<std::size_t>(count), &error_number)) {
            ThrowIo(environment, ErrnoMessage("writing PTY", error_number));
            return;
        }
        position += count;
        remaining -= count;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_pocketssh_app_nativeprocess_NativePtyBridge_nativeResize(
        JNIEnv* environment,
        jclass,
        jlong handle,
        jint rows,
        jint columns) {
    if (rows < 1 || rows > USHRT_MAX || columns < 1 || columns > USHRT_MAX) {
        Throw(environment, "java/lang/IllegalArgumentException", "invalid terminal size");
        return;
    }
    std::shared_ptr<PtyProcess> process = FindProcess(environment, handle);
    if (process == nullptr) {
        return;
    }
    int error_number = 0;
    if (!process->Resize(rows, columns, &error_number)) {
        ThrowIo(environment, ErrnoMessage("resizing PTY", error_number));
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_pocketssh_app_nativeprocess_NativePtyBridge_nativeSignal(
        JNIEnv* environment,
        jclass,
        jlong handle,
        jint signal_number) {
    constexpr std::array<int, 8> allowed_signals = {
            SIGHUP, SIGINT, SIGQUIT, SIGKILL, SIGTERM, SIGSTOP, SIGCONT, SIGWINCH};
    if (std::find(allowed_signals.begin(), allowed_signals.end(), signal_number)
            == allowed_signals.end()) {
        Throw(environment, "java/lang/IllegalArgumentException", "unsupported signal");
        return;
    }
    std::shared_ptr<PtyProcess> process = FindProcess(environment, handle);
    if (process == nullptr) {
        return;
    }
    int error_number = 0;
    if (!process->SignalForeground(signal_number, &error_number)) {
        ThrowIo(environment, ErrnoMessage("signaling PTY process", error_number));
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_pocketssh_app_nativeprocess_NativePtyBridge_nativeWait(
        JNIEnv* environment,
        jclass,
        jlong handle) {
    std::shared_ptr<PtyProcess> process = FindProcess(environment, handle);
    if (process == nullptr) {
        return 255;
    }
    int error_number = 0;
    int result = process->Wait(true, &error_number);
    if (result == kStillRunning) {
        ThrowIo(environment, ErrnoMessage("waiting for PTY process", error_number));
        return 255;
    }
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_pocketssh_app_nativeprocess_NativePtyBridge_nativePoll(
        JNIEnv* environment,
        jclass,
        jlong handle) {
    std::shared_ptr<PtyProcess> process = FindProcess(environment, handle);
    if (process == nullptr) {
        return 255;
    }
    int error_number = 0;
    int result = process->Wait(false, &error_number);
    if (result == kStillRunning && error_number != 0) {
        ThrowIo(environment, ErrnoMessage("polling PTY process", error_number));
        return 255;
    }
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_com_pocketssh_app_nativeprocess_NativePtyBridge_nativeRelease(
        JNIEnv*,
        jclass,
        jlong handle) {
    std::shared_ptr<PtyProcess> process;
    {
        std::lock_guard<std::mutex> lock(registry_mutex);
        auto iterator = registry.find(handle);
        if (iterator == registry.end()) {
            return;
        }
        process = std::move(iterator->second);
        registry.erase(iterator);
    }
    process->ShutdownAndReap();
}
