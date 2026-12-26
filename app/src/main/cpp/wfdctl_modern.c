/*
 * wfdctl —— wpa_supplicant 控制接口客户端，用于注入 Wi-Fi Display Sink 的 WFD IE。
 *
 * 为什么需要它：Windows 的「连接到无线显示器」靠扫描 beacon/probe response 里的
 * WFD IE 来发现设备，而该 IE 只能由 wpa_supplicant 广播。应用层调
 * WifiP2pManager.setWFDInfo() 需要 signature 级的 CONFIGURE_WIFI_DISPLAY 权限，
 * 普通应用必定拿到 SecurityException（实测日志：
 * "Wifi Display Permission denied"）。
 *
 * 绕过办法是直接和 wpa_supplicant 的控制 socket 对话，但那个 socket 属主是 wifi 用户
 * 且受 SELinux 保护，所以本程序需要由 su 拉起。ROM 通常不带 wpa_cli，故自带一个。
 *
 * 打包方式：CMake 将两个独立目标分别命名为 libwfdctl.so 和
 * libwfdctl_modern.so；AGP 将其放入 nativeLibraryDir，随后由对应通道的 su 路径执行。
 *
 * 协议：控制接口是 UNIX datagram socket，收发纯文本。客户端回包端使用抽象 UNIX
 * socket，避免文件系统 Socket 的属主与 SELinux 标签问题。
 *
 * 用法：libwfdctl.so <ctrl_socket> <命令> [命令...]
 * 例如：libwfdctl.so @android:wpa_wlan0 "SET wifi_display 1" \
 *                   "WFD_SUBELEM_SET 0 00111c440032" "P2P_LISTEN"
 *
 * 只在 supplicant 明确回复 OK 时返回成功；send() 成功或无回复都不等于广播已配置。
 */
#include <errno.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <stddef.h>
#include <unistd.h>

#define CTRL_REPLY_TIMEOUT_US 750000 /* 750 ms; tolerate a briefly busy P2P supplicant */

static int ctrl_fd = -1;

static socklen_t unix_address_length(const struct sockaddr_un *addr, int abstract)
{
    if (abstract) {
        size_t name_len = strnlen(addr->sun_path + 1, sizeof(addr->sun_path) - 1);
        return (socklen_t) (offsetof(struct sockaddr_un, sun_path) + 1 + name_len);
    }
    return (socklen_t) (offsetof(struct sockaddr_un, sun_path) +
                        strnlen(addr->sun_path, sizeof(addr->sun_path)) + 1);
}

static int ctrl_open(const char *server_path)
{
    struct sockaddr_un local, dest;
    char local_name[80];
    int server_is_abstract = server_path[0] == '@';

    ctrl_fd = socket(AF_UNIX, SOCK_DGRAM, 0);
    if (ctrl_fd < 0) {
        fprintf(stderr, "socket() failed: %s\n", strerror(errno));
        return -1;
    }

    /*
     * Use an abstract local endpoint for replies. The previous implementation
     * created a filesystem socket alongside wpa_supplicant's socket and then
     * chowned it to wifi. On Android 10+ that inode still receives the caller's
     * SELinux label, so the supplicant may silently fail to send a reply even
     * though send() succeeds. Abstract UNIX sockets avoid the filesystem label
     * and owner/group mismatch entirely.
     */
    memset(&local, 0, sizeof(local));
    local.sun_family = AF_UNIX;
    local.sun_path[0] = '\0';
    if (snprintf(local_name, sizeof(local_name), "wfdctl_%d_%ld",
                 (int) getpid(), (long) getuid()) < 0) {
        fprintf(stderr, "failed to format local abstract socket name\n");
        close(ctrl_fd);
        ctrl_fd = -1;
        return -1;
    }
    if (strlen(local_name) >= sizeof(local.sun_path) - 1) {
        fprintf(stderr, "local abstract socket name is too long\n");
        close(ctrl_fd);
        ctrl_fd = -1;
        return -1;
    }
    memcpy(local.sun_path + 1, local_name, strlen(local_name));
    if (bind(ctrl_fd, (struct sockaddr *) &local,
             unix_address_length(&local, 1)) < 0) {
        fprintf(stderr, "bind(@%s) failed: %s\n", local_name, strerror(errno));
        close(ctrl_fd);
        ctrl_fd = -1;
        return -1;
    }

    memset(&dest, 0, sizeof(dest));
    dest.sun_family = AF_UNIX;
    if (server_is_abstract) {
        size_t name_len = strlen(server_path + 1);
        if (name_len == 0 || name_len >= sizeof(dest.sun_path) - 1) {
            fprintf(stderr, "invalid abstract control socket name: %s\n", server_path);
            close(ctrl_fd);
            ctrl_fd = -1;
            return -1;
        }
        dest.sun_path[0] = '\0';
        memcpy(dest.sun_path + 1, server_path + 1, name_len);
    } else {
        size_t path_len = strlen(server_path);
        if (path_len == 0 || path_len >= sizeof(dest.sun_path)) {
            fprintf(stderr, "control socket path is too long: %s\n", server_path);
            close(ctrl_fd);
            ctrl_fd = -1;
            return -1;
        }
        memcpy(dest.sun_path, server_path, path_len + 1);
    }

    if (connect(ctrl_fd, (struct sockaddr *) &dest,
                unix_address_length(&dest, server_is_abstract)) < 0) {
        fprintf(stderr, "connect(%s) failed: %s\n", server_path, strerror(errno));
        close(ctrl_fd);
        ctrl_fd = -1;
        return -1;
    }
    fprintf(stderr, "connected control socket %s using abstract reply endpoint @%s\n",
            server_path, local_name);
    return 0;
}

/*
 * 发一条命令并读取 supplicant 的明确确认。
 * 仅收到 OK 才算命令被控制面接受。send() 成功或 recv() 超时都不能证明
 * WFD IE 已配置；之前把“无回复”当成功会在 SELinux 拦截/错误命令时制造假阳性。
 * 即使收到 OK，也只证明 supplicant 控制面接受了配置，不保证驱动一定把
 * WFD IE 放入无线 Beacon / Probe Response。
 */
static int ctrl_request_expected(const char *cmd, const char *expected_reply)
{
    char reply[4096];
    struct timeval tv;
    int attempt;
    int attempts = strcmp(cmd, "PING") == 0 ? 1 : 2;
    int timeout_us = strcmp(cmd, "PING") == 0 ? 250000 : CTRL_REPLY_TIMEOUT_US;

    tv.tv_sec = timeout_us / 1000000;
    tv.tv_usec = timeout_us % 1000000;
    if (setsockopt(ctrl_fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv)) < 0) {
        fprintf(stderr, "setsockopt(SO_RCVTIMEO) failed: %s\n", strerror(errno));
        return -1;
    }

    /* A busy Wi-Fi service may defer one reply briefly. Configuration commands are
     * idempotent, so one bounded retry is safer than failing the entire WFD startup. */
    for (attempt = 0; attempt < attempts; attempt++) {
        ssize_t n;
        if (send(ctrl_fd, cmd, strlen(cmd), 0) < 0) {
            fprintf(stderr, "send(%s) failed: %s\n", cmd, strerror(errno));
            return -1;
        }

        n = recv(ctrl_fd, reply, sizeof(reply) - 1, 0);
        if (n <= 0) {
            if (attempt + 1 < attempts && (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR)) {
                usleep(120000);
                continue;
            }
            fprintf(stderr, "%s -> no reply after %d attempt(s), %d ms each (%s)\n",
                    cmd, attempt + 1, timeout_us / 1000,
                    n == 0 ? "empty response" : strerror(errno));
            return -1;
        }

        reply[n] = '\0';
        while (n > 0 && (reply[n - 1] == '\n' || reply[n - 1] == '\r'))
            reply[--n] = '\0';
        printf("%s -> %s\n", cmd, reply);
        fflush(stdout);
        if (strcmp(reply, expected_reply) != 0) {
            fprintf(stderr, "%s expected %s but supplicant replied: %s\n",
                    cmd, expected_reply, reply);
            return -1;
        }
        return 0;
    }
    return -1;
}

static int ctrl_request(const char *cmd)
{
    return ctrl_request_expected(cmd, "OK");
}

int main(int argc, char *argv[])
{
    int i, rc = 0;

    if (argc < 3) {
        fprintf(stderr, "usage: %s <ctrl_socket> <command> [command...]\n", argv[0]);
        return 2;
    }

    if (ctrl_open(argv[1]) < 0) {
        return 1;
    }

    /* A socket pathname existing does not prove it is the active supplicant
     * control endpoint. PING avoids sending WFD commands into stale/wrong sockets. */
    if (ctrl_request_expected("PING", "PONG") < 0) {
        if (ctrl_fd >= 0)
            close(ctrl_fd);
        return 3;
    }

    for (i = 2; i < argc; i++) {
        if (ctrl_request(argv[i]) < 0)
            rc = 1;
    }

    if (ctrl_fd >= 0)
        close(ctrl_fd);
    return rc;
}
