#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

// This unprivileged launcher accepts one TUN descriptor from its Android parent.
// No endpoints, configuration files or credentials are passed in argv.
int main(int argc, char **argv) {
    if (argc != 3 || argv[1][0] != '/') return 10;
    pid_t parent = getppid();
    if (parent <= 1 || prctl(PR_SET_PDEATHSIG, SIGKILL) || getppid() != parent) return 11;
    // A candidate is tested with only a local authenticated SOCKS listener.
    // Never pass the active TUN to two processes.
    if (!strcmp(argv[2], "--probe")) {
        execl(argv[1], argv[1], "run", "-format", "json", "-c", "stdin:", (char *)NULL);
        return 19;
    }
    struct sockaddr_un addr = {.sun_family = AF_UNIX};
    size_t n = strlen(argv[2]);
    if (n < 20 || n > sizeof(addr.sun_path)-1) return 12;
    memcpy(addr.sun_path + 1, argv[2], n);
    alarm(10);
    int listener = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (listener < 0 || bind(listener,(struct sockaddr *)&addr,
            (socklen_t)(offsetof(struct sockaddr_un,sun_path)+1+n)) || listen(listener,1)) return 13;
    int peer = accept4(listener, NULL, NULL, SOCK_CLOEXEC);
    close(listener);
    struct ucred owner;
    socklen_t len = sizeof(owner);
    if (peer < 0 || getsockopt(peer, SOL_SOCKET, SO_PEERCRED, &owner, &len) ||
        owner.uid != getuid() || owner.pid != parent) return 14;
    union { char buf[CMSG_SPACE(sizeof(int))]; struct cmsghdr align; } ancillary;
    char byte = 0;
    struct iovec vec = {.iov_base = &byte, .iov_len = 1};
    struct msghdr msg = { .msg_iov = &vec, .msg_iovlen = 1,
        .msg_control = ancillary.buf, .msg_controllen = sizeof(ancillary.buf) };
    if (recvmsg(peer, &msg, 0) != 1 || byte != 'T' || (msg.msg_flags & MSG_CTRUNC)) return 15;
    struct cmsghdr *c = CMSG_FIRSTHDR(&msg);
    if (!c || c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_RIGHTS ||
        c->cmsg_len != CMSG_LEN(sizeof(int))) return 16;
    int fd;
    memcpy(&fd, CMSG_DATA(c), sizeof(fd));
    if (fd < 3 || fcntl(fd, F_SETFD, 0)) return 17;
    char value[24];
    snprintf(value, sizeof(value), "%d", fd);
    if (setenv("XRAY_TUN_FD", value, 1) || write(peer,"K",1) != 1) return 18;
    close(peer);
    alarm(0);
    execl(argv[1], argv[1], "run", "-format", "json", "-c", "stdin:", (char *)NULL);
    return 19;
}
