/* Compatibility definitions used only when building Termux PRoot against musl. */
#ifndef POCKETSSH_PROOT_MUSL_H
#define POCKETSSH_PROOT_MUSL_H

#ifndef __ASSEMBLER__
#include <errno.h>

#ifndef VERSION
#define VERSION "5.1.107.92"
#endif

/* musl exposes the 64-bit interfaces under their unsuffixed Linux names. */
#define rlimit64 rlimit
#define statfs64 statfs

/* Linux uapi value; glibc/bionic expose it under _GNU_SOURCE, musl does not. */
#ifndef MSG_COPY
#define MSG_COPY 040000
#endif

/* GNU-compatible retry helper used by PRoot's SysV IPC extension. */
#ifndef TEMP_FAILURE_RETRY
#define TEMP_FAILURE_RETRY(expression)                                             \
	({                                                                         \
		__typeof__(expression) pocketssh_retry_result;                       \
		do {                                                                 \
			pocketssh_retry_result = (expression);                         \
		} while (pocketssh_retry_result == -1 && errno == EINTR);             \
		pocketssh_retry_result;                                                \
	})
#endif

/* musl names the ARM register array generically; PRoot uses glibc/bionic aliases. */
#if defined(__arm__)
#ifndef ARM_cpsr
#define ARM_cpsr uregs[16]
#endif
#ifndef PSR_T_BIT
#define PSR_T_BIT (1U << 5)
#endif
#endif

#endif /* !__ASSEMBLER__ */

#endif
