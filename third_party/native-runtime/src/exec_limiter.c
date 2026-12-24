/* SPDX-License-Identifier: 0BSD */

#include <errno.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/resource.h>
#include <sys/types.h>
#include <unistd.h>

extern char **environ;

static void die_errno(const char *operation)
{
	int saved_errno = errno;
	fprintf(stderr, "pocketssh-exec-limiter: %s: %s\n", operation,
	        strerror(saved_errno));
	exit(125);
}

static void set_fixed_limit(int resource, rlim_t ceiling, const char *name,
			    int optional)
{
	struct rlimit current;
	struct rlimit limited;

	if (getrlimit(resource, &current) < 0) {
		if (optional && (errno == EINVAL || errno == ENOSYS))
			return;
		die_errno(name);
	}

	limited.rlim_cur = current.rlim_max < ceiling ? current.rlim_max : ceiling;
	limited.rlim_max = limited.rlim_cur;
	if (setrlimit(resource, &limited) < 0) {
		if (optional && (errno == EINVAL || errno == ENOSYS))
			return;
		die_errno(name);
	}
}

int main(int argc, char **argv)
{
	struct rlimit no_core = { 0, 0 };
	pid_t original_parent;

	if (argc < 2) {
		fprintf(stderr,
		        "usage: pocketssh-exec-limiter PROGRAM [ARGUMENT ...]\n");
		return 64;
	}

	original_parent = getppid();
	if (prctl(PR_SET_PDEATHSIG, SIGHUP) < 0)
		die_errno("PR_SET_PDEATHSIG");
	if (original_parent <= 1 || getppid() != original_parent) {
		raise(SIGHUP);
		_exit(128 + SIGHUP);
	}

	if (setrlimit(RLIMIT_CORE, &no_core) < 0)
		die_errno("RLIMIT_CORE");
	set_fixed_limit(RLIMIT_NOFILE, 256, "RLIMIT_NOFILE", 0);
#ifdef RLIMIT_NPROC
	set_fixed_limit(RLIMIT_NPROC, 64, "RLIMIT_NPROC", 1);
#endif

	execve(argv[1], &argv[1], environ);
	die_errno("execve");
}
