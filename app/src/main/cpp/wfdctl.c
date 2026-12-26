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
 * 打包方式：编译产物命名为 libwfdctl.so，这样会被 AGP 打进 APK 的 jniLibs，
 * 解压到 nativeLibraryDir 且带可执行权限，可以用 su 直接执行。
 *
 * 协议：控制接口是 UNIX datagram socket，收发纯文本。客户端自己的 socket 必须建在
 * wpa_supplicant 能写回的目录里（继承 wifi_data_file 的 SELinux 标签）并 chown 给 wifi。
 *
 * 用法：libwfdctl.so <ctrl_socket> <命令> [命令...]
 * 例如：libwfdctl.so /data/misc/wifi/sockets/p2p0 "SET wifi_display 1" \
 *                   "WFD_SUBELEM_SET 0 000600111c440032"
 *
 * 只在 supplicant 明确回复 OK 时返回成功；send() 成功或无回复都不等于广播已配置。
 */
#include <errno.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

#define WIFI_UID 1010 /* AID_WIFI */

static int ctrl_fd = -1;
static char local_path[108];

static int ctrl_open(const char *server_path)
{
    struct sockaddr_un local, dest;
    char dir[108];
    char pid_text[16];
    char *dir_end;
    size_t dir_len;
    size_t suffix_len;
    size_t pid_len;

    ctrl_fd = socket(AF_UNIX, SOCK_DGRAM, 0);
    if (ctrl_fd < 0) {
        fprintf(stderr, "socket() failed: %s\n", strerror(errno));
        return -1;
    }

    snprintf(dir, sizeof(dir), "%s", server_path);
    dir_end = strrchr(dir, '/');
    if (dir_end)
        *dir_end = '\0';
    dir_len = strlen(dir);
    suffix_len = sizeof("/wfdctl_") - 1;
    if (snprintf(pid_text, sizeof(pid_text), "%d", (int) getpid()) < 0) {
        fprintf(stderr, "failed to format local socket PID\n");
        close(ctrl_fd);
        ctrl_fd = -1;
        return -1;
    }
    pid_len = strlen(pid_text);
    if (dir_len + suffix_len + pid_len >= sizeof(local_path)) {
        fprintf(stderr, "control socket directory is too long: %s\n", dir);
        close(ctrl_fd);
        ctrl_fd = -1;
        return -1;
    }
    memcpy(local_path, dir, dir_len);
    memcpy(local_path + dir_len, "/wfdctl_", suffix_len);
    memcpy(local_path + dir_len + suffix_len, pid_text, pid_len + 1);

    memset(&local, 0, sizeof(local));
    local.sun_family = AF_UNIX;
    snprintf(local.sun_path, sizeof(local.sun_path), "%s", local_path);
    unlink(local_path);
    if (bind(ctrl_fd, (struct sockaddr *) &local, sizeof(local)) < 0) {
        fprintf(stderr, "bind(%s) failed: %s\n", local_path, strerror(errno));
        return -1;
    }
    /* wpa_supplicant 以 wifi 用户运行，回包要能写进来 */
    if (chown(local_path, WIFI_UID, WIFI_UID) < 0)
        fprintf(stderr, "warn: chown failed: %s\n", strerror(errno));
    if (chmod(local_path, 0770) < 0)
        fprintf(stderr, "warn: chmod failed: %s\n", strerror(errno));

    memset(&dest, 0, sizeof(dest));
    dest.sun_family = AF_UNIX;
    snprintf(dest.sun_path, sizeof(dest.sun_path), "%s", server_path);
    if (connect(ctrl_fd, (struct sockaddr *) &dest, sizeof(dest)) < 0) {
        fprintf(stderr, "connect(%s) failed: %s\n", server_path, strerror(errno));
        return -1;
    }
    return 0;
}

/*
 * 发一条命令并读取 supplicant 的明确确认。
 * 仅收到 OK 才算命令被控制面接受。send() 成功或 recv() 超时都不能证明
 * WFD IE 已配置；之前把“无回复”当成功会在 SELinux 拦截/错误命令时制造假阳性。
 * 即使收到 OK，也只证明 supplicant 控制面接受了配置，不保证驱动一定把
 * WFD IE 放入无线 Beacon / Probe Response。
 */
static int ctrl_request(const char *cmd)
{
    char reply[4096];
    struct timeval tv;
    ssize_t n;

    if (send(ctrl_fd, cmd, strlen(cmd), 0) < 0) {
        fprintf(stderr, "send(%s) failed: %s\n", cmd, strerror(errno));
        return -1;
    }

    /* Supplicant control replies are normally immediate; keep a bounded wait for OEMs. */
    tv.tv_sec = 0;
    tv.tv_usec = 500000;
    if (setsockopt(ctrl_fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv)) < 0) {
        fprintf(stderr, "setsockopt(SO_RCVTIMEO) failed: %s\n", strerror(errno));
        return -1;
    }

    n = recv(ctrl_fd, reply, sizeof(reply) - 1, 0);
    if (n <= 0) {
        fprintf(stderr, "%s -> no reply (%s); refusing to report success\n",
                cmd, n == 0 ? "empty response" : strerror(errno));
        return -1;
    }

    reply[n] = '\0';
    while (n > 0 && (reply[n - 1] == '\n' || reply[n - 1] == '\r'))
        reply[--n] = '\0';
    printf("%s -> %s\n", cmd, reply);
    if (strcmp(reply, "OK") != 0) {
        fprintf(stderr, "%s rejected by supplicant: %s\n", cmd, reply);
        return -1;
    }
    return 0;
}

int main(int argc, char *argv[])
{
    int i, rc = 0;

    if (argc < 3) {
        fprintf(stderr, "usage: %s <ctrl_socket> <command> [command...]\n", argv[0]);
        return 2;
    }

    if (ctrl_open(argv[1]) < 0) {
        if (local_path[0])
            unlink(local_path);
        return 1;
    }

    for (i = 2; i < argc; i++) {
        if (ctrl_request(argv[i]) < 0)
            rc = 1;
    }

    if (ctrl_fd >= 0)
        close(ctrl_fd);
    if (local_path[0])
        unlink(local_path);
    return rc;
}
