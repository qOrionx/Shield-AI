// Root helper of the transparent mode. Creates an ordinary network interface, hands it to the application and
// routes other applications into it by kernel rules, so Android itself has no VPN and shows none.
//
//   roottun <abstract socket> <uid of our application> <interface> <mtu> <table>
//
// The socket lives as long as the application: when it closes, all rules are removed and the phone goes back to
// its usual network. Commands, one per line:
//   go                                 start routing
//   skip 10123,10456                   applications that go past the interface
//   uid 6 10.0.0.1 40000 1.1.1.1 443   which application owns the connection, answered with "<uid>\n"
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/fib_rules.h>
#include <linux/if.h>
#include <linux/if_tun.h>
#include <linux/inet_diag.h>
#include <linux/netlink.h>
#include <linux/rtnetlink.h>
#include <linux/sock_diag.h>
#include <signal.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

#define PREF 5000 // before every rule of Android except "local"
#define LOCAL (PREF + 3) // addresses of the home network stay outside
#define APPS (PREF + 4)  // and the next one: two generations take turns
#define PAST (PREF + 6)  // where LOCAL jumps to
#define PREFS 7
#define DNS_UID 1051
#define APP_FIRST 10000
#define APP_LAST 19999
#define SHELL_UID 2000
#define MAX_SKIP 256

static int table_id, own_uid;
static char ifname[IFNAMSIZ];
static int route_fd = -1, diag_fd = -1;
static unsigned seq;

static int nl_open(int proto) {
    int fd = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, proto);
    struct timeval tv = {.tv_sec = 1};
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
    struct sockaddr_nl a = {.nl_family = AF_NETLINK};
    if (fd >= 0 && connect(fd, (struct sockaddr *)&a, sizeof a) != 0) { close(fd); return -1; }
    return fd;
}

static void attr(struct nlmsghdr *n, int type, const void *data, int len) {
    struct rtattr *r = (struct rtattr *)((char *)n + NLMSG_ALIGN(n->nlmsg_len));
    r->rta_type = type;
    r->rta_len = RTA_LENGTH(len);
    memcpy(RTA_DATA(r), data, len);
    n->nlmsg_len = NLMSG_ALIGN(n->nlmsg_len) + RTA_ALIGN(r->rta_len);
}

struct rule { int pref, action, uid_first, uid_last, proto, port; const char *oif, *dst; int dst_len; };

// Adds or deletes one rule; returns 0 or the error of the kernel.
static int rule(int cmd, int family, const struct rule *r) {
    struct { struct nlmsghdr n; struct fib_rule_hdr h; char buf[256]; } q = {0};
    q.n.nlmsg_len = NLMSG_LENGTH(sizeof q.h);
    q.n.nlmsg_type = cmd;
    q.n.nlmsg_flags = NLM_F_REQUEST | NLM_F_ACK | (cmd == RTM_NEWRULE ? NLM_F_CREATE | NLM_F_EXCL : 0);
    q.n.nlmsg_seq = ++seq;
    q.h.family = family;
    q.h.action = r->action;
    __u32 pref = r->pref, table = table_id;
    attr(&q.n, FRA_PRIORITY, &pref, 4);
    if (r->action == FR_ACT_TO_TBL) attr(&q.n, FRA_TABLE, &table, 4);
    if (r->action == FR_ACT_GOTO) { __u32 target = PAST; attr(&q.n, FRA_GOTO, &target, 4); }
    if (r->dst) {
        unsigned char a[16];
        if (inet_pton(family, r->dst, a) != 1) return EINVAL;
        q.h.dst_len = r->dst_len;
        attr(&q.n, FRA_DST, a, family == AF_INET ? 4 : 16);
    }
    if (r->oif) attr(&q.n, FRA_OIFNAME, r->oif, strlen(r->oif) + 1);
    if (r->uid_last) {
        struct fib_rule_uid_range u = {r->uid_first, r->uid_last};
        attr(&q.n, FRA_UID_RANGE, &u, sizeof u);
    }
    if (r->proto) { __u8 p = r->proto; attr(&q.n, FRA_IP_PROTO, &p, 1); }
    if (r->port) {
        struct fib_rule_port_range p = {r->port, r->port};
        attr(&q.n, FRA_DPORT_RANGE, &p, sizeof p);
    }
    if (send(route_fd, &q, q.n.nlmsg_len, 0) < 0) return errno;
    char buf[1024];
    for (;;) {
        ssize_t n = recv(route_fd, buf, sizeof buf, 0);
        if (n <= 0) return errno ? errno : EIO;
        struct nlmsghdr *h = (struct nlmsghdr *)buf;
        if (h->nlmsg_seq != seq) continue;
        return h->nlmsg_type == NLMSG_ERROR ? -((struct nlmsgerr *)NLMSG_DATA(h))->error : 0;
    }
}

static int add(const struct rule *r) {
    int v6 = r->dst && strchr(r->dst, ':'), v4 = r->dst && !v6;
    int e4 = v6 ? 0 : rule(RTM_NEWRULE, AF_INET, r), e6 = v4 ? 0 : rule(RTM_NEWRULE, AF_INET6, r);
    if (e4 == EEXIST) e4 = 0;
    if (e6 && e6 != EEXIST && e6 != EAFNOSUPPORT) return e6;
    return e4;
}

// Deletes everything with the priority, no matter what is inside: also the leftovers of a killed helper.
static void drop(int pref) {
    char cmd[160];
    snprintf(cmd, sizeof cmd,
             "for f in -4 -6; do i=0; while [ $i -lt 600 ] && ip $f rule del pref %d; do i=$((i+1)); done; done >/dev/null 2>&1", pref);
    system(cmd);
}

static void cleanup(void) {
    for (int i = 0; i < PREFS; i++) drop(PREF + i);
}

static int by_value(const void *a, const void *b) { return *(const int *)a - *(const int *)b; }

static int generation;

static int route_apps(char *list) {
    int skip[MAX_SKIP + 1], n = 0;
    skip[n++] = own_uid;
    for (char *s = list ? strtok(list, ",") : NULL; s && n <= MAX_SKIP; s = strtok(NULL, ",")) {
        int uid = atoi(s);
        if (uid >= APP_FIRST && uid <= APP_LAST) skip[n++] = uid;
    }
    qsort(skip, n, sizeof *skip, by_value);
    int next = 1 - generation, err = 0, from = APP_FIRST;
    struct rule r = {.pref = APPS + next, .action = FR_ACT_TO_TBL};
    for (int i = 0; i <= n && !err; i++) {
        int to = i < n ? skip[i] - 1 : APP_LAST;
        if (from <= to) { r.uid_first = from; r.uid_last = to; err = add(&r); }
        if (i < n) from = skip[i] + 1;
    }
    r.uid_first = r.uid_last = SHELL_UID;
    if (!err) err = add(&r);
    // The new set works before the old one goes away, so nothing slips past in between.
    drop(APPS + (err ? next : generation));
    if (!err) generation = next;
    return err;
}

static int start(void) {
    const struct rule rules[] = {
        {.pref = PREF, .action = FR_ACT_TO_TBL, .oif = ifname},
        // Names are looked up by the system on behalf of applications.
        {.pref = PREF + 1, .action = FR_ACT_TO_TBL, .uid_first = DNS_UID, .uid_last = DNS_UID, .proto = IPPROTO_UDP, .port = 53},
        {.pref = PREF + 1, .action = FR_ACT_TO_TBL, .uid_first = DNS_UID, .uid_last = DNS_UID, .proto = IPPROTO_TCP, .port = 53},
        // Without an answer here the system falls back to ordinary DNS, which is handled above.
        {.pref = PREF + 2, .action = FR_ACT_UNREACHABLE, .uid_first = DNS_UID, .uid_last = DNS_UID, .proto = IPPROTO_TCP, .port = 853},
        {.pref = PREF + 2, .action = FR_ACT_UNREACHABLE, .uid_first = DNS_UID, .uid_last = DNS_UID, .proto = IPPROTO_UDP, .port = 853},
        {.pref = PREF + 2, .action = FR_ACT_UNREACHABLE, .uid_first = DNS_UID, .uid_last = DNS_UID, .proto = IPPROTO_UDP, .port = 443},
    };
    for (size_t i = 0; i < sizeof rules / sizeof *rules; i++) {
        int e = add(&rules[i]);
        if (e) return e;
    }
    // Printers, TVs, routers and other devices nearby are reached directly, as if there were no VPN: through the
    // interface they could neither be found nor open a connection to the phone. Names are already handled above.
    static const struct { const char *dst; int len; } local[] = {
        {"192.168.0.0", 16}, {"10.0.0.0", 8}, {"172.16.0.0", 12}, {"169.254.0.0", 16}, {"224.0.0.0", 4}, {"255.255.255.255", 32},
        {"fe80::", 10}, {"fc00::", 7}, {"ff00::", 8},
    };
    const struct rule past = {.pref = PAST, .action = FR_ACT_NOP};
    int nearby = add(&past) == 0; // a kernel without such rules only loses the shortcut
    for (size_t i = 0; nearby && i < sizeof local / sizeof *local; i++) {
        const struct rule r = {.pref = LOCAL, .action = FR_ACT_GOTO, .dst = local[i].dst, .dst_len = local[i].len};
        add(&r);
    }
    return route_apps(NULL);
}

static int diag(int family, int proto, const void *src, int sp, const void *dst, int dp) {
    int len = family == AF_INET ? 4 : 16;
    struct { struct nlmsghdr n; struct inet_diag_req_v2 r; } q = {0};
    q.n.nlmsg_len = sizeof q;
    q.n.nlmsg_type = SOCK_DIAG_BY_FAMILY;
    q.n.nlmsg_flags = NLM_F_REQUEST;
    q.n.nlmsg_seq = ++seq;
    q.r.sdiag_family = family;
    q.r.sdiag_protocol = proto;
    q.r.idiag_states = -1;
    q.r.id.idiag_sport = htons(sp);
    q.r.id.idiag_dport = htons(dp);
    memcpy(q.r.id.idiag_src, src, len);
    memcpy(q.r.id.idiag_dst, dst, len);
    q.r.id.idiag_cookie[0] = q.r.id.idiag_cookie[1] = INET_DIAG_NOCOOKIE;
    if (send(diag_fd, &q, sizeof q, 0) < 0) return -1;
    char buf[4096];
    for (;;) {
        ssize_t n = recv(diag_fd, buf, sizeof buf, 0);
        if (n < (ssize_t)NLMSG_HDRLEN) return -1;
        struct nlmsghdr *h = (struct nlmsghdr *)buf;
        if (h->nlmsg_seq != seq) continue;
        if (h->nlmsg_type != SOCK_DIAG_BY_FAMILY) return -1;
        return (int)((struct inet_diag_msg *)NLMSG_DATA(h))->idiag_uid;
    }
}

static int owner(int proto, const char *src, int sp, const char *dst, int dp) {
    unsigned char s[16], d[16], sm[16] = {[10] = 0xff, [11] = 0xff}, dm[16] = {[10] = 0xff, [11] = 0xff};
    int family = strchr(src, ':') ? AF_INET6 : AF_INET;
    if (inet_pton(family, src, s) != 1 || inet_pton(family, dst, d) != 1) return -1;
    int uid = diag(family, proto, s, sp, d, dp);
    // Kernels disagree on which side of a UDP request is local.
    if (uid < 0 && proto == IPPROTO_UDP) uid = diag(family, proto, d, dp, s, sp);
    if (uid < 0 && family == AF_INET) {
        memcpy(sm + 12, s, 4);
        memcpy(dm + 12, d, 4);
        uid = diag(AF_INET6, proto, sm, sp, dm, dp);
        if (uid < 0 && proto == IPPROTO_UDP) uid = diag(AF_INET6, proto, dm, dp, sm, sp);
    }
    return uid;
}

static int loopback(int family, const __be32 *a) {
    if (family == AF_INET) return (ntohl(a[0]) >> 24) == 127;
    if (a[0] || a[1]) return 0;
    return a[2] == 0 ? ntohl(a[3]) == 1 : a[2] == htonl(0xffff) && (ntohl(a[3]) >> 24) == 127;
}

static int ours(int family, const __be32 *a) {
    if (family == AF_INET) return ntohl(a[0]) == 0x0a6f0001;
    if (!a[0] && !a[1] && a[2] == htonl(0xffff)) return ntohl(a[3]) == 0x0a6f0001;
    return ntohl(a[0]) == 0xfd000111 && !a[1] && !a[2] && ntohl(a[3]) == 1;
}

// Closes connections that cannot continue on the other route, as Android does when a VPN comes or goes. Otherwise
// applications wait for a dead connection: the push service of Google did so for many minutes.
// inside: connections made through the interface; otherwise those of applications made before it.
static void hang_up(int inside) {
    static struct inet_diag_sockid ids[4096];
    static const int kinds[][2] = {{AF_INET, IPPROTO_TCP}, {AF_INET6, IPPROTO_TCP}, {AF_INET, IPPROTO_UDP}, {AF_INET6, IPPROTO_UDP}};
    for (size_t k = 0; k < sizeof kinds / sizeof *kinds; k++) {
        int family = kinds[k][0], count = 0, done = 0;
        struct { struct nlmsghdr n; struct inet_diag_req_v2 r; } q = {0};
        q.n.nlmsg_len = sizeof q;
        q.n.nlmsg_type = SOCK_DIAG_BY_FAMILY;
        q.n.nlmsg_flags = NLM_F_REQUEST | NLM_F_DUMP;
        q.n.nlmsg_seq = ++seq;
        q.r.sdiag_family = family;
        q.r.sdiag_protocol = kinds[k][1];
        q.r.idiag_states = (1 << 1) | (1 << 2) | (1 << 8); // established, being established, closed by the other side
        if (send(diag_fd, &q, sizeof q, 0) < 0) continue;
        static char buf[32768];
        while (!done) {
            ssize_t n = recv(diag_fd, buf, sizeof buf, 0);
            if (n <= 0) break;
            for (struct nlmsghdr *h = (struct nlmsghdr *)buf; NLMSG_OK(h, n); h = NLMSG_NEXT(h, n)) {
                if (h->nlmsg_seq != seq) continue;
                if (h->nlmsg_type == NLMSG_DONE || h->nlmsg_type == NLMSG_ERROR) { done = 1; break; }
                struct inet_diag_msg *m = NLMSG_DATA(h);
                int uid = (int)m->idiag_uid, in = ours(family, m->id.idiag_src);
                int app = uid >= APP_FIRST && uid <= APP_LAST && uid != own_uid && !loopback(family, m->id.idiag_src);
                if ((inside ? in : app && !in) && count < 4096) ids[count++] = m->id;
            }
        }
        for (int i = 0; i < count; i++) {
            q.n.nlmsg_type = SOCK_DESTROY;
            q.n.nlmsg_flags = NLM_F_REQUEST;
            q.n.nlmsg_seq = ++seq;
            q.r.id = ids[i];
            send(diag_fd, &q, sizeof q, 0);
        }
    }
}

static int open_tun(int mtu) {
    int fd = open("/dev/tun", O_RDWR | O_CLOEXEC | O_NONBLOCK);
    if (fd < 0) return -1;
    struct ifreq ifr = {0};
    ifr.ifr_flags = IFF_TUN | IFF_NO_PI;
    strncpy(ifr.ifr_name, ifname, IFNAMSIZ - 1);
    if (ioctl(fd, TUNSETIFF, &ifr) != 0) { close(fd); return -1; }
    char cmd[640];
    snprintf(cmd, sizeof cmd,
             "ip link set dev %1$s mtu %2$d up && ip addr add 10.111.0.1/30 dev %1$s && "
             "ip route replace default dev %1$s table %3$d && "
             "{ ip -6 addr add fd00:111::1/126 dev %1$s nodad; ip -6 route replace default dev %1$s table %3$d; :; } >/dev/null 2>&1",
             ifname, mtu, table_id);
    if (system(cmd) != 0) { close(fd); return -1; }
    return fd;
}

static int send_fd(int sock, int fd) {
    char c = 'T', ctl[CMSG_SPACE(sizeof fd)] = {0};
    struct iovec io = {&c, 1};
    struct msghdr m = {.msg_iov = &io, .msg_iovlen = 1, .msg_control = ctl, .msg_controllen = sizeof ctl};
    struct cmsghdr *h = CMSG_FIRSTHDR(&m);
    h->cmsg_level = SOL_SOCKET;
    h->cmsg_type = SCM_RIGHTS;
    h->cmsg_len = CMSG_LEN(sizeof fd);
    memcpy(CMSG_DATA(h), &fd, sizeof fd);
    return sendmsg(sock, &m, MSG_NOSIGNAL) == 1 ? 0 : -1;
}

static volatile sig_atomic_t stop;
static void on_signal(int s) { stop = 1; }

int main(int argc, char **argv) {
    if (argc != 6 || getuid() != 0) return 2;
    own_uid = atoi(argv[2]);
    strncpy(ifname, argv[3], IFNAMSIZ - 1);
    for (char *c = ifname; *c; c++)
        if (!((*c >= 'a' && *c <= 'z') || (*c >= '0' && *c <= '9'))) return 2;
    int mtu = atoi(argv[4]);
    table_id = atoi(argv[5]);
    if (own_uid < APP_FIRST || mtu < 1280 || table_id < 1) return 2;

    int sock = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    struct sockaddr_un a = {.sun_family = AF_UNIX};
    size_t len = strlen(argv[1]);
    if (len == 0 || len > sizeof a.sun_path - 1) return 2;
    memcpy(a.sun_path + 1, argv[1], len);
    if (connect(sock, (struct sockaddr *)&a, offsetof(struct sockaddr_un, sun_path) + 1 + len) != 0) { perror("connect"); return 3; }

    // Outlive "su": the end of the socket is the only reason to finish.
    pid_t pid = fork();
    if (pid < 0) return 3;
    if (pid > 0) return 0;
    setsid();
    prctl(PR_SET_NAME, "avtoshield-tun");
    struct sigaction sa = {.sa_handler = on_signal};
    sigaction(SIGTERM, &sa, NULL);
    sigaction(SIGINT, &sa, NULL);
    signal(SIGHUP, SIG_IGN);
    signal(SIGPIPE, SIG_IGN);
    int null = open("/dev/null", O_RDWR);
    for (int i = 0; i < 3; i++) dup2(null, i);

    route_fd = nl_open(NETLINK_ROUTE);
    diag_fd = nl_open(NETLINK_SOCK_DIAG);
    cleanup();
    int tun = open_tun(mtu);
    if (tun < 0 || route_fd < 0 || send_fd(sock, tun) != 0) return 4;
    close(tun); // the interface lives as long as the application holds it

    char line[4096];
    size_t have = 0;
    while (!stop) {
        ssize_t n = recv(sock, line + have, sizeof line - 1 - have, 0);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) break;
        have += n;
        line[have] = 0;
        char *p = line, *e;
        while ((e = strchr(p, '\n'))) {
            *e = 0;
            char src[64], dst[64], out[16];
            int proto, sp, dp, res = -1;
            if (strcmp(p, "go") == 0) { res = start(); if (res == 0) hang_up(0); }
            else if (strncmp(p, "skip ", 5) == 0) res = route_apps(p + 5);
            else if (sscanf(p, "uid %d %63s %d %63s %d", &proto, src, &sp, dst, &dp) == 5) res = owner(proto, src, sp, dst, dp);
            int l = snprintf(out, sizeof out, "%d\n", res);
            if (send(sock, out, l, MSG_NOSIGNAL) != l) { stop = 1; break; }
            p = e + 1;
        }
        have = strlen(p);
        memmove(line, p, have + 1);
        if (have >= sizeof line - 1) have = 0;
    }
    cleanup();
    hang_up(1);
    return 0;
}
