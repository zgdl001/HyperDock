/*
 * hd_touchd —— HyperDock 内置底角触发守护进程
 *
 * 编译（zig cc，aarch64 musl 静态）：
 *   zig cc -target aarch64-linux-musl -O2 -static -o hd_touchd hd_touchd.c
 *
 * 运行方式（Java 侧以 su 启动，stdin/stdout 走管道）：
 *   su -c '/data/data/com.hyperdock.app/files/hd_touchd <W> <H> <maxX> <maxY>'
 *
 * 生命周期：
 *   1) 找到物理触摸节点（INPUT_PROP_DIRECT + ABS），打开 O_RDWR。
 *   2) 创建 /dev/uinput 虚拟多点触控设备（复刻物理面板参数 + INPUT_PROP_DIRECT），
 *      写进 /proc 后由内核生成 inputN/eventM。
 *   3) 等待 2.5s，让系统 InputReader 挂载新设备（否则注入事件被丢弃）。
 *   4) 对物理触摸节点执行 EVIOCGRAB(1) 独占。
 *   5) 进入 poll 主循环：同时监听 物理 evdev / stdin 两个 fd。
 *
 * 退出条件（任一满足即清理并退出）：
 *   - stdin EOF（Java 侧进程销毁 / 管道关闭）；
 *   - stdin 收到 "EXIT" 指令；
 *   - 收到 SIGTERM / SIGINT / SIGHUP。
 * 清理顺序：EVIOCGRAB(0) → UI_DEV_DESTROY → close。
 *
 * 裁决规则（坐标单位：屏幕像素，由启动参数换算面板单位）：
 *   - 只监控左右下角：y >= 0.90*H 且 (x < 0.13*W 或 x > 0.87*W)。
 *   - 非角区（含底部中间 74% 小白条区域）：0 延迟直接透传给 uinput。
 *   - 角区落指后暂存帧，最多 120ms 或位移达阈值：
 *       · 向屏内斜滑/竖滑（dy>=48 且 |dx|<=2.5*dy）→ 整段吞掉，输出 "TRIGGER CORNER_L/R"，
 *         后续直到抬指全部吞掉；
 *       · 原地点击 / 超时未动 / 纯横滑 → 缓存帧按序 flush 给 uinput。
 *   - 缓冲期间检测到多指（第二指按下）→ 立刻 flush 缓存并切直通。
 *   - stdin 下发 "GUARD x1 y1 x2 y2" / "GUARD OFF" 维持"点空白收起"：
 *     GUARD 生效时，落指点在 guard 矩形之外且非角落 → 输出 "BLANK_TAP x y" 并吞掉该手势。
 *
 * 输出协议（stdout，行缓冲，全部以 \n 结尾）：
 *   READY
 *   TRIGGER CORNER_L
 *   TRIGGER CORNER_R
 *   BLANK_TAP <x> <y>
 *   EXIT
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <linux/uinput.h>
#include <poll.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#define MAX_SLOTS 16
#define STASH_EVENTS 4096

/* 批量写入 uinput 的总超时兜底（毫秒）：EAGAIN 时等 POLLOUT 续写，绝不丢抬手帧 */
#define WRITE_TIMEOUT_MS 50

/* 面板 direct 触摸的 PROP 位。Linux 标准 INPUT_PROP_DIRECT = 1，掩码 1 << 1 = 0x2。
 * find_touch_node 里用「掩码匹配」（prop & PROP_DIRECT_BIT）。
 * setup_uinput 里 UI_SET_PROPBIT 传的是 bit index，必须用 PROP_DIRECT_INDEX = 1
 * （即 INPUT_PROP_DIRECT）。传 2 会设置成 INPUT_PROP_BUTTONPAD 笔记本触摸板，
 * 导致 Android 弹出鼠标光标。 */
#define PROP_DIRECT_BIT 0x2
#define PROP_DIRECT_INDEX 1

/* 判裁决参数（像素） */
#define CORNER_TOP_F 0.90f
#define CORNER_SIDE_F 0.13f
#define SWIPE_DY 48
#define DX_DY_RATIO 2.5f
#define BUFFER_MAX_MS 120
#define GUARD_SLACK 40.0f

static volatile sig_atomic_t g_stop = 0;

static int g_screen_w = 1440;
static int g_screen_h = 3200;
static int g_abs_max_x = 14400;
static int g_abs_max_y = 32000;

static int g_phys_fd = -1;
static int g_ui_fd = -1;

/* 面板单位 -> 像素换算因子 */
static float g_sx = 10.0f;
static float g_sy = 10.0f;

/* MT 槽位状态 */
static int g_slot_x[MAX_SLOTS];
static int g_slot_y[MAX_SLOTS];
static int g_slot_down[MAX_SLOTS];
static int g_cur_slot = 0;
static int g_primary = -1;

/* 手势判定状态 */
static int g_finger_count = 0;
static int g_multi = 0;
static int g_swallow = 0;        /* 本次手势整体吞掉 */
static float g_down_px = 0, g_down_py = 0;
static long long g_down_ms = 0;
static int g_in_corner = 0;      /* 起手是否在角区 */
static int g_left_side = 0;
static int g_corner_mask = 3; /* 1 left, 2 right; disabled sides pass through */
static int g_guard_on = 0;
static int g_paused = 0;         /* 息屏/锁屏暂停：不判底角、不判 GUARD，纯直通 */
static float g_gL = 0, g_gT = 0, g_gR = 0, g_gB = 0;

/* 内核事件队列溢出（SYN_DROPPED）后的丢弃态：丢弃到下一个 SYN_REPORT 为止 */
static int g_dropped = 0;

/* 暂存缓冲：缓存多帧 input_event（角区手势判定期间暂存，最多 STASH_EVENTS 条） */
static struct input_event g_stash[STASH_EVENTS];
static int g_stash_n = 0;

/* 当前帧缓冲：累积一个完整 SYN 帧的所有 input_event，帧末统一裁决 */
#define FRAME_MAX 64
static struct input_event g_cur_frame[FRAME_MAX];
static int g_cur_frame_n = 0;

/* 前置声明（定义在下方） */
static void fwd(const struct input_event *ev);
static void flush_stash(void);

/* 把当前帧追加进 g_stash；容量不足则先 flush 保序再追加 */
static void stash_cur_frame(void) {
    if (g_stash_n + g_cur_frame_n > STASH_EVENTS) {
        flush_stash();
    }
    for (int i = 0; i < g_cur_frame_n; i++) {
        g_stash[g_stash_n++] = g_cur_frame[i];
    }
}

static long long now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static void out(const char *s) {
    /* stdout 已设 O_NONBLOCK，写不出去也不阻塞主循环 */
    dprintf(STDOUT_FILENO, "%s\n", s);
}

/* 找 INPUT_PROP_DIRECT 且带 ABS 的触摸节点 */
static int find_touch_node(char *outbuf, size_t outlen) {
    FILE *f = fopen("/proc/bus/input/devices", "r");
    if (!f) return -1;
    char line[512];
    char name[256] = {0};
    char handlers[512] = {0};
    int prop = 0, has_abs = 0;
    while (fgets(line, sizeof(line), f)) {
        if (!strncmp(line, "N: Name=", 8)) {
            snprintf(name, sizeof(name), "%s", line + 8);
            char *nl = strchr(name, '\n');
            if (nl) *nl = 0;
        } else if (!strncmp(line, "B: PROP=", 8)) {
            prop = (int)strtol(line + 8, NULL, 16);
        } else if (!strncmp(line, "B: ABS=", 7)) {
            has_abs = 1;
        } else if (!strncmp(line, "H: Handlers=", 12)) {
            snprintf(handlers, sizeof(handlers), "%s", line + 12);
            char *nl = strchr(handlers, '\n');
            if (nl) *nl = 0;
        } else if (line[0] == '\n') {
            /* 块结束：此时 name/prop/has_abs 已读全，再判断 */
            /* 跳过自身创建的 HyperDock 虚拟设备，防止自套娃抓到 uinput 而非物理屏 */
            int is_hyperdock = (strstr(name, "HyperDock") != NULL);
            if (!is_hyperdock &&
                (prop & PROP_DIRECT_BIT) && has_abs && handlers[0]) {
                char *p = strstr(handlers, "event");
                if (p) {
                    snprintf(outbuf, outlen, "/dev/input/event%d", atoi(p + 5));
                    fclose(f);
                    return 0;
                }
            }
            name[0] = 0;
            handlers[0] = 0;
            prop = 0;
            has_abs = 0;
        }
    }
    fclose(f);
    return -1;
}

static void phys_to_px(int rx, int ry, float *px, float *py) {
    *px = rx / g_sx;
    *py = ry / g_sy;
}

static void uinput_put(int type, int code, int value) {
    struct input_event ev;
    memset(&ev, 0, sizeof(ev));
    ev.type = (unsigned short)type;
    ev.code = (unsigned short)code;
    ev.value = value;
    if (write(g_ui_fd, &ev, sizeof(ev)) != (ssize_t)sizeof(ev)) {
        /* 忽略：uinput fd 已设 O_NONBLOCK，偶发写失败无碍 */
    }
}

static void fwd(const struct input_event *ev) {
    if (g_ui_fd < 0) return;
    write(g_ui_fd, ev, sizeof(*ev));
}

/* 单次批量 write n 条 event 到 uinput，处理部分写入（EINTR 重试）。
 * uinput fd 已设 O_NONBLOCK：遇到 EAGAIN 时**不能丢弃剩余事件**——高负载下被丢掉的
 * 往往是抬手帧（TRACKING_ID=-1 / BTN_TOUCH=0），系统会以为手指一直按在屏幕上。
 * 改为 poll 等 g_ui_fd 的 POLLOUT 就绪后继续写完；整个批量写入设 50ms 总超时兜底，
 * 防止极端情况下死锁主循环。 */
static void write_batch(const struct input_event *evs, int n) {
    if (g_ui_fd < 0 || n <= 0) return;
    const char *p = (const char *)evs;
    size_t total = (size_t)n * sizeof(struct input_event);
    long long deadline = 0;
    while (total > 0) {
        ssize_t w = write(g_ui_fd, p, total);
        if (w > 0) {
            p += w;
            total -= (size_t)w;
            continue;
        }
        if (w < 0 && errno == EINTR) {
            continue;
        }
        if (w < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            long long now = now_ms();
            if (deadline == 0) deadline = now + WRITE_TIMEOUT_MS;
            if (now >= deadline) {
                break; /* 超时兜底：放弃余量，避免主循环被卡死 */
            }
            struct pollfd pfd;
            pfd.fd = g_ui_fd;
            pfd.events = POLLOUT;
            pfd.revents = 0;
            int left = (int)(deadline - now);
            if (left < 1) left = 1;
            int pr = poll(&pfd, 1, left);
            if (pr < 0 && errno == EINTR) {
                continue;
            }
            if (pr <= 0) {
                break; /* 超时或 poll 错误 */
            }
            continue; /* POLLOUT 就绪：续写剩余字节 */
        }
        /* 真错误或 write 返回 0：放弃余量，避免死循环 */
        break;
    }
}

/* 把当前帧整体写入 uinput（单次批量 write，减少系统调用） */
static void fwd_cur_frame(void) {
    write_batch(g_cur_frame, g_cur_frame_n);
}

/* 把缓存帧按序 flush 给 uinput（单次批量 write） */
static void flush_stash(void) {
    write_batch(g_stash, g_stash_n);
    g_stash_n = 0;
}

/* 重置手势状态。
 * 注意：绝对不要在这里清 g_stash_n / g_cur_frame_n ——
 *   g_stash_n 由 flush_stash() / ACT_SWALLOW 分支负责清，
 *   g_cur_frame_n 由 main() 在转发完当前帧后统一清 0。
 * 否则全屏抬手帧（TRACKING_ID=-1 / BTN_TOUCH=0）会在 fwd_cur_frame()
 * 之前被清空，每一次松手信号都丢失，造成上滑/多任务卡顿。 */
static void reset_gesture(void) {
    g_primary = -1;
    g_multi = 0;
    g_swallow = 0;
    g_finger_count = 0;
    g_in_corner = 0;
    for (int i = 0; i < MAX_SLOTS; i++) g_slot_down[i] = 0;
}

static int in_corner(float px, float py) {
    if (py < g_screen_h * CORNER_TOP_F) return 0;
    return ((g_corner_mask & 1) && px < g_screen_w * CORNER_SIDE_F) ||
           ((g_corner_mask & 2) && px > g_screen_w * (1.0f - CORNER_SIDE_F));
}

static int in_guard(float px, float py) {
    if (!g_guard_on) return 0;
    return px >= g_gL - GUARD_SLACK && px <= g_gR + GUARD_SLACK &&
           py >= g_gT - GUARD_SLACK && py <= g_gB + GUARD_SLACK;
}

static int swipe_is_trigger(float dx, float dy) {
    if (dy <= 0) return 0;
    float adx = dx < 0 ? -dx : dx;
    if (adx > dy * DX_DY_RATIO) return 0; /* 纯横滑 */
    return dy >= SWIPE_DY;
}

/* 帧级裁决结果 */
enum frame_action {
    ACT_PASS = 0,    /* 整帧直通：flush stash 后写入 uinput */
    ACT_STASH = 2,   /* 整帧暂存：追加进 g_stash，不向 uinput 写任何字节 */
    ACT_SWALLOW = 1, /* 整帧吞掉：清空 g_stash 并丢弃本帧 */
};

/* SYN_DROPPED：物理事件流被内核丢弃过一段，虚拟 uinput 侧可能还停留在"手指按下"状态。
 * 主动给 uinput 发一帧全抬事件（每个按下槽位 TRACKING_ID=-1 + BTN_TOUCH=0），
 * 避免半截残帧/丢帧让系统以为手指一直按在屏幕上。 */
static void release_all_fingers(void) {
    if (g_ui_fd < 0) return;
    struct input_event rel[2 * MAX_SLOTS + 2];
    int n = 0;
    for (int i = 0; i < MAX_SLOTS; i++) {
        if (!g_slot_down[i]) continue;
        memset(&rel[n], 0, sizeof(rel[n]));
        rel[n].type = EV_ABS;
        rel[n].code = ABS_MT_SLOT;
        rel[n].value = i;
        n++;
        memset(&rel[n], 0, sizeof(rel[n]));
        rel[n].type = EV_ABS;
        rel[n].code = ABS_MT_TRACKING_ID;
        rel[n].value = -1;
        n++;
    }
    memset(&rel[n], 0, sizeof(rel[n]));
    rel[n].type = EV_KEY;
    rel[n].code = BTN_TOUCH;
    rel[n].value = 0;
    n++;
    memset(&rel[n], 0, sizeof(rel[n]));
    rel[n].type = EV_SYN;
    rel[n].code = SYN_REPORT;
    rel[n].value = 0;
    n++;
    write_batch(rel, n);
}

/* 更新槽位状态（在追加帧前调用，保证 g_finger_count 等状态同步） */
static void ingest_event(const struct input_event *ev) {
    int type = ev->type;
    int code = ev->code;
    int value = ev->value;

    if (type == EV_SYN) {
        if (code == SYN_DROPPED) {
            /* 事件流断过：先释放虚拟设备上还可能按着的手指，再清空暂存与手势状态 */
            release_all_fingers();
            g_stash_n = 0;
            g_cur_frame_n = 0;
            reset_gesture();
            g_dropped = 1;
        }
        return;
    }

    if (type == EV_ABS) {
        switch (code) {
            case ABS_MT_SLOT:
                g_cur_slot = (value >= 0 && value < MAX_SLOTS) ? value : 0;
                break;
            case ABS_MT_TRACKING_ID:
                if (value < 0) {
                    if (g_slot_down[g_cur_slot]) {
                        g_slot_down[g_cur_slot] = 0;
                        /* 下限保护：异常事件流重复抬起时不能把计数减成负数，否则手势卡死 */
                        if (g_finger_count > 0) g_finger_count--;
                    }
                } else {
                    if (!g_slot_down[g_cur_slot]) {
                        g_slot_down[g_cur_slot] = 1;
                        g_finger_count++;
                        if (g_finger_count > 1) g_multi = 1;
                    }
                }
                break;
            case ABS_MT_POSITION_X:
                g_slot_x[g_cur_slot] = value;
                break;
            case ABS_MT_POSITION_Y:
                g_slot_y[g_cur_slot] = value;
                break;
            default:
                break;
        }
    }
}

/* 在 SYN_REPORT 帧末对整个帧做裁决。返回 enum frame_action。 */
static int judge_frame(void) {
    /* 缓冲期间出现第二指：立刻放行，g_stash 和当前帧全刷给 uinput 转直通 */
    if (g_multi) {
        g_multi = 0;
        g_swallow = 0;
        g_in_corner = 0;
        return ACT_PASS;
    }

    /* 全部抬起（手指已离屏）：结束本手势 */
    if (g_finger_count <= 0) {
        if (g_swallow) {
            /* 整段吞到尾：抬起帧也吞掉。
             * 必须完整重置所有手势状态（g_multi/g_in_corner/g_finger_count/
             * g_slot_down 等），避免残留状态污染下一次触摸。 */
            g_swallow = 0;
            g_primary = -1;
            g_multi = 0;
            g_in_corner = 0;
            g_finger_count = 0;
            for (int i = 0; i < MAX_SLOTS; i++) g_slot_down[i] = 0;
            return ACT_SWALLOW;
        }
        reset_gesture();
        return ACT_PASS;
    }

    /* 新手指起手 */
    if (g_primary < 0) {
        g_primary = g_cur_slot;
        float px, py;
        phys_to_px(g_slot_x[g_primary], g_slot_y[g_primary], &px, &py);
        g_down_px = px;
        g_down_py = py;
        g_down_ms = now_ms();
        g_left_side = px < g_screen_w * 0.5f;
        /* 面板已弹出（g_guard_on）或息屏/锁屏暂停（g_paused）时暂停底角暂存，消除圆钮/键盘边角键的 120ms 延迟或误吞，锁屏下也不误触发 */
        g_in_corner = (g_guard_on || g_paused) ? 0 : in_corner(px, py);

        if (!g_in_corner) {
            /* 非角区：先看 guard 点空白收起 */
            if (g_guard_on && !in_guard(px, py)) {
                char buf[64];
                snprintf(buf, sizeof(buf), "BLANK_TAP %d %d", (int)px, (int)py);
                out(buf);
                g_swallow = 1;
                return ACT_SWALLOW;
            }
            g_swallow = 0;
            return ACT_PASS;
        }

        /* 角区落指：进入暂存 */
        g_swallow = 0;
        return ACT_STASH;
    }

    /* 已有主手指 */
    if (g_swallow) {
        return ACT_SWALLOW; /* 已决定吞，后续整段吞 */
    }
    if (!g_in_corner) {
        return ACT_PASS; /* 非角区直通 */
    }

    /* 角区继续判定位移 */
    float px, py;
    phys_to_px(g_slot_x[g_primary], g_slot_y[g_primary], &px, &py);
    float dx = px - g_down_px;
    float dy = g_down_py - py;
    long long dt = now_ms() - g_down_ms;

    if (swipe_is_trigger(dx, dy)) {
        g_swallow = 1;
        char buf[32];
        snprintf(buf, sizeof(buf), "TRIGGER CORNER_%c", g_left_side ? 'L' : 'R');
        out(buf);
        return ACT_SWALLOW;
    }

    if (dt > BUFFER_MAX_MS) {
        /* 超时未动：flush 缓存，转直通 */
        flush_stash();
        g_in_corner = 0;
        return ACT_PASS;
    }

    return ACT_STASH; /* 继续暂存 */
}

static int setup_uinput(void) {
    g_ui_fd = open("/dev/uinput", O_RDWR | O_NONBLOCK);
    if (g_ui_fd < 0) return -1;

    int bits[][2] = {
        {UI_SET_PROPBIT, PROP_DIRECT_INDEX},
        {UI_SET_EVBIT, EV_SYN}, {UI_SET_EVBIT, EV_KEY}, {UI_SET_EVBIT, EV_ABS},
        {UI_SET_KEYBIT, BTN_TOUCH},
        {UI_SET_ABSBIT, ABS_MT_SLOT}, {UI_SET_ABSBIT, ABS_MT_POSITION_X},
        {UI_SET_ABSBIT, ABS_MT_POSITION_Y}, {UI_SET_ABSBIT, ABS_MT_TRACKING_ID},
    };
    for (unsigned i = 0; i < sizeof(bits) / sizeof(bits[0]); i++) {
        if (ioctl(g_ui_fd, bits[i][0], bits[i][1]) < 0) return -1;
    }

    struct uinput_abs_setup as;
    int axes[][3] = {
        {ABS_MT_SLOT, 0, MAX_SLOTS - 1},
        {ABS_MT_POSITION_X, 0, g_abs_max_x},
        {ABS_MT_POSITION_Y, 0, g_abs_max_y},
        {ABS_MT_TRACKING_ID, 0, 65535},
    };
    for (unsigned i = 0; i < sizeof(axes) / sizeof(axes[0]); i++) {
        memset(&as, 0, sizeof(as));
        as.code = axes[i][0];
        as.absinfo.minimum = axes[i][1];
        as.absinfo.maximum = axes[i][2];
        as.absinfo.fuzz = 0;
        as.absinfo.flat = 0;
        as.absinfo.resolution = 0;
        if (ioctl(g_ui_fd, UI_ABS_SETUP, &as) < 0) return -1;
    }

    struct uinput_setup us;
    memset(&us, 0, sizeof(us));
    us.id.bustype = BUS_VIRTUAL;
    us.id.vendor = 0x4859; /* "HY" */
    us.id.product = 0x0002;
    us.id.version = 1;
    snprintf(us.name, sizeof(us.name), "HyperDock Touch Relay");
    if (ioctl(g_ui_fd, UI_DEV_SETUP, &us) < 0) return -1;
    if (ioctl(g_ui_fd, UI_DEV_CREATE) < 0) return -1;
    return 0;
}

static void cleanup(void) {
    if (g_phys_fd >= 0) {
        ioctl(g_phys_fd, EVIOCGRAB, (void *)0);
        close(g_phys_fd);
        g_phys_fd = -1;
    }
    if (g_ui_fd >= 0) {
        ioctl(g_ui_fd, UI_DEV_DESTROY);
        close(g_ui_fd);
        g_ui_fd = -1;
    }
}

static void on_signal(int sig) {
    (void)sig;
    g_stop = 1;
}

static void parse_cmd(char *line) {
    char *nl = strchr(line, '\n');
    if (nl) *nl = 0;
    if (!strncmp(line, "EXIT", 4)) {
        g_stop = 1;
        return;
    }
    if (!strncmp(line, "CORNERS ", 8)) {
        int mask = 3;
        if (sscanf(line, "CORNERS %d", &mask) == 1) g_corner_mask = mask & 3;
        return;
    }
    if (!strncmp(line, "PAUSE", 5)) {
        int v = 0;
        if (sscanf(line, "PAUSE %d", &v) == 1) {
            if (v != 0) {
                g_paused = 1;
                g_guard_on = 0;
                /* 底角暂存尚未吐出：清空缓存并吞掉本次手势剩余帧，
                 * 既不向系统遗留半截按下态（防假按住），也不在息屏/锁屏瞬间误触发呼出 */
                if (g_in_corner && !g_swallow) {
                    g_in_corner = 0;
                    g_swallow = 1;
                }
                g_stash_n = 0;
            } else {
                g_paused = 0;
            }
        }
        return;
    }
    if (!strncmp(line, "GUARD", 5)) {
        if (!strncmp(line, "GUARD OFF", 9)) {
            g_guard_on = 0;
            return;
        }
        int x1, y1, x2, y2;
        if (sscanf(line, "GUARD %d %d %d %d", &x1, &y1, &x2, &y2) == 4) {
            g_gL = x1; g_gT = y1; g_gR = x2; g_gB = y2;
            g_guard_on = 1;
        }
        return;
    }
}

int main(int argc, char **argv) {
    if (argc >= 5) {
        g_screen_w = atoi(argv[1]);
        g_screen_h = atoi(argv[2]);
        g_abs_max_x = atoi(argv[3]);
        g_abs_max_y = atoi(argv[4]);
        if (argc >= 6) g_corner_mask = atoi(argv[5]) & 3;
    }
    if (g_screen_w > 0) g_sx = (float)g_abs_max_x / (float)g_screen_w;
    if (g_screen_h > 0) g_sy = (float)g_abs_max_y / (float)g_screen_h;

    /* 父进程（App）意外退出时由内核立即发 SIGTERM 回收本进程，秒级释放 grab/uinput；
     * 不再依赖主循环定时轮询 getppid()。 */
    prctl(PR_SET_PDEATHSIG, SIGTERM);
    if (getppid() == 1) {
        /* 竞态：prctl 生效前父进程已退出 */
        return 0;
    }

    /* 提升调度优先级，避免系统多任务动画高负载时抢占触摸转发 */
    setpriority(PRIO_PROCESS, 0, -15);

    /* stdout 非阻塞：写不出去不卡主循环 */
    int fl = fcntl(STDOUT_FILENO, F_GETFL, 0);
    fcntl(STDOUT_FILENO, F_SETFL, fl | O_NONBLOCK);

    signal(SIGTERM, on_signal);
    signal(SIGINT, on_signal);
    signal(SIGHUP, on_signal);
    signal(SIGPIPE, SIG_IGN);

    /* 1) 找物理触摸节点 */
    char node[128];
    if (find_touch_node(node, sizeof(node)) != 0) {
        out("NODE_NOT_FOUND"); /* 找不到节点 */
        return 1;
    }
    out(node);
    g_phys_fd = open(node, O_RDWR | O_NONBLOCK);
    if (g_phys_fd < 0) {
        out("OPEN_FAIL");
        return 2;
    }

    /* 2) 创建 uinput */
    if (setup_uinput() != 0) {
        out("UINPUT_FAIL");
        cleanup();
        return 3;
    }

    /* 3) 等 InputReader 挂载（2.5s） */
    usleep(2500000);

    /* 4) 独占物理节点 */
    if (ioctl(g_phys_fd, EVIOCGRAB, (void *)1) < 0) {
        out("GRAB_FAIL");
        cleanup();
        return 4;
    }

    out("READY");

    /* 5) poll 主循环：物理 evdev + stdin */
    struct pollfd pfds[2];
    pfds[0].fd = g_phys_fd;
    pfds[0].events = POLLIN;
    pfds[1].fd = STDIN_FILENO;
    pfds[1].events = POLLIN;

    struct input_event ev;
    char cmdline[256];
    int cmd_len = 0;
    pid_t parent0 = getppid();

    while (!g_stop) {
        /* 父进程（app）已死并被 init 收养：主动退出，避免成为占着 grab 的孤儿进程 */
        if (parent0 != 1 && getppid() == 1) break;

        /* 平时 poll_ms = -1（内核事件驱动，零唤醒、0% CPU）；仅在底角 120ms 暂存判定窗口
         * 内才用 20ms 超时检测静止长按超时。 */
        int poll_ms = (g_in_corner && !g_swallow && g_stash_n > 0) ? 20 : -1;
        int r = poll(pfds, 2, poll_ms);
        if (r < 0) {
            if (errno == EINTR) continue;
            break;
        }

        /* poll 超时（r==0）：角区暂存且手指静止未上报新事件，检测长按超时 */
        if (r == 0) {
            if (g_in_corner && !g_swallow && g_stash_n > 0 &&
                now_ms() - g_down_ms > BUFFER_MAX_MS) {
                flush_stash();
                g_in_corner = 0;
            }
        }

        /* 物理事件 */
        if (pfds[0].revents & POLLIN) {
            ssize_t n = read(g_phys_fd, &ev, sizeof(ev));
            while (n == (ssize_t)sizeof(ev)) {
                /* SYN_DROPPED 之后到下一个 SYN_REPORT 之间的残帧全部丢弃 */
                if (g_dropped) {
                    g_cur_frame_n = 0;
                    if (ev.type == EV_SYN && ev.code == SYN_REPORT) g_dropped = 0;
                    n = read(g_phys_fd, &ev, sizeof(ev));
                    continue;
                }
                /* 每条事件先更新槽位状态，再追加进当前帧 */
                ingest_event(&ev);
                if (g_dropped) {
                    g_cur_frame_n = 0;
                    n = read(g_phys_fd, &ev, sizeof(ev));
                    continue;
                }
                if (g_cur_frame_n < FRAME_MAX) {
                    g_cur_frame[g_cur_frame_n++] = ev;
                } else {
                    /* 帧溢出（异常）：直接透传整帧保活 */
                    fwd_cur_frame();
                    g_cur_frame_n = 0;
                }

                /* 帧末（SYN_REPORT）：对整帧做一次裁决 */
                if (ev.type == EV_SYN && ev.code == SYN_REPORT) {
                    int action = judge_frame();
                    if (action == ACT_PASS) {
                        flush_stash();
                        fwd_cur_frame();
                    } else if (action == ACT_SWALLOW) {
                        g_stash_n = 0; /* 整段手势一字节不漏给系统 */
                    } else { /* ACT_STASH */
                        stash_cur_frame();
                    }
                    g_cur_frame_n = 0;
                }

                n = read(g_phys_fd, &ev, sizeof(ev));
            }
        }

        /* stdin 指令 */
        if (pfds[1].revents & POLLIN) {
            ssize_t n = read(STDIN_FILENO, cmdline + cmd_len,
                             sizeof(cmdline) - 1 - cmd_len);
            if (n <= 0) {
                /* EOF：Java 侧断开 */
                break;
            }
            cmd_len += n;
            cmdline[cmd_len] = 0;
            char *p;
            while ((p = strchr(cmdline, '\n')) != NULL) {
                *p = 0;
                parse_cmd(cmdline);
                cmd_len -= (p - cmdline) + 1;
                memmove(cmdline, p + 1, cmd_len + 1);
            }
        }
        /* 管道对端关闭（app 进程被强杀/force-stop）：此时 poll 只置 POLLHUP 而不置 POLLIN，
           原逻辑会漏判并导致 poll 立即返回空转（占满 CPU 且永不释放 grab）。必须显式处理。 */
        if (pfds[1].revents & (POLLHUP | POLLERR | POLLNVAL)) {
            break;
        }
    }

    out("EXIT");
    cleanup();
    return 0;
}
