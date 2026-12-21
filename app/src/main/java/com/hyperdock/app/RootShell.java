package com.hyperdock.app;

import android.util.Log;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Root 通道：常驻 su 交互进程 + 分帧读取。
 *
 * <p>稳定性加固：
 * <ul>
 *   <li>通过 {@code ProcessBuilder.redirectErrorStream(true)} 合并 stderr，
 *       杜绝长期驻留后 stderr 管道写满 64KB 导致 su 死锁；</li>
 *   <li>阻塞队列设置 4096 行上限，防止异常输出撑爆堆内存。</li>
 * </ul>
 */
public final class RootShell {

    private static final String TAG = "HyperDock";
    private static final String SENTINEL = "__HD_EOF_9F3A__";
    private static final long DEFAULT_TIMEOUT_MS = 2500L;
    private static final int QUEUE_CAP = 4096;

    /** su 命令尝试序列：不同 su 实现对 stdin 交互模式支持不同 */
    private static final String[][] CANDIDATES = {
            {"su", "-c", "sh"},
            {"su"},
            {"su", "0", "sh"}
    };

    private static final ReentrantLock LOCK = new ReentrantLock();

    private static Process proc;
    private static BufferedWriter stdin;
    private static LinkedBlockingQueue<String> lines;
    private static Thread pump;
    private static int candidateIdx = 0;
    private static volatile boolean daemonOk = false;

    private RootShell() {
    }

    // ---------------------------------------------------------------- 对外 API

    /** 探测是否已有 uid=0。 */
    public static boolean hasRoot() {
        return exec("id").contains("uid=0");
    }

    /** 主动触发一次 su 提权（会弹 Magisk / 超级用户 授权框）。 */
    public static boolean requestRoot() {
        reset();
        return hasRoot();
    }

    /** 执行命令并返回 stdout，失败返回空串。 */
    public static String exec(String cmd) {
        String out = execTimed(cmd, DEFAULT_TIMEOUT_MS);
        return out == null ? "" : out;
    }

    /**
     * 执行命令，超时返回 null（区别于"执行成功但无输出"的空串）。
     */
    public static String execTimed(String cmd, long timeoutMs) {
        LOCK.lock();
        try {
            if (!ensureDaemon()) {
                return forkExec(cmd);
            }
            // 清空前一次超时可能残留的旧行，防止串帧
            lines.clear();
            try {
                stdin.write(cmd);
                stdin.write("\n");
                stdin.write("echo " + SENTINEL + "\n");
                stdin.flush();
            } catch (Throwable t) {
                Log.w(TAG, "su daemon write failed, falling back to fork: " + t);
                reset();
                return forkExec(cmd);
            }

            StringBuilder sb = new StringBuilder(512);
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (true) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) {
                    Log.w(TAG, "su daemon timeout (" + timeoutMs + "ms): " + cmd);
                    reset();
                    return sb.length() == 0 ? null : sb.toString();
                }
                String line = lines.poll(left, TimeUnit.MILLISECONDS);
                if (line == null) {
                    reset();
                    return sb.length() == 0 ? null : sb.toString();
                }
                if (SENTINEL.equals(line.trim())) break;
                sb.append(line).append('\n');
            }
            return sb.toString();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Throwable t) {
            Log.w(TAG, "su exec failed: " + t);
            reset();
            return null;
        } finally {
            LOCK.unlock();
        }
    }

    /** 只关心能否发出去（am start / service call 这类不读返回值的命令）。 */
    public static boolean run(String cmd) {
        String out = execTimed(cmd, DEFAULT_TIMEOUT_MS);
        if (out == null) return false;
        String low = out.toLowerCase();
        return !(low.contains("error") || low.contains("exception") || low.contains("denied"));
    }

    /** 关闭常驻进程（Service 销毁时调用，避免残留 root shell）。 */
    public static void shutdown() {
        reset();
        daemonOk = false;
    }

    public static boolean isDaemonAlive() {
        Process p = proc;
        return daemonOk && p != null && p.isAlive();
    }

    // ---------------------------------------------------------------- daemon 管理

    private static boolean ensureDaemon() {
        if (isDaemonAlive() && stdin != null && lines != null) return true;

        for (int i = 0; i < CANDIDATES.length; i++) {
            int idx = (candidateIdx + i) % CANDIDATES.length;
            if (tryStart(CANDIDATES[idx])) {
                candidateIdx = idx;
                daemonOk = true;
                Log.i(TAG, "su daemon ready via: " + String.join(" ", CANDIDATES[idx]));
                return true;
            }
            reset();
        }
        daemonOk = false;
        Log.w(TAG, "su daemon unavailable, using fork per command");
        return false;
    }

    private static boolean tryStart(String[] argv) {
        try {
            // redirectErrorStream(true) 合并 stderr，彻底避免 stderr 管道满导致 su 挂死
            Process p = new ProcessBuilder(argv).redirectErrorStream(true).start();
            BufferedWriter w = new BufferedWriter(new OutputStreamWriter(p.getOutputStream()));
            final BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            final LinkedBlockingQueue<String> q = new LinkedBlockingQueue<>(QUEUE_CAP);

            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        String line;
                        while ((line = r.readLine()) != null) {
                            if (!q.offer(line)) {
                                q.poll();
                                q.offer(line);
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }, "hyperdock-su-reader");
            t.setDaemon(true);
            t.start();

            proc = p;
            stdin = w;
            lines = q;
            pump = t;

            w.write("id\n");
            w.write("echo " + SENTINEL + "\n");
            w.flush();

            StringBuilder sb = new StringBuilder();
            long deadline = System.currentTimeMillis() + 1500L;
            while (System.currentTimeMillis() < deadline) {
                String line = q.poll(200, TimeUnit.MILLISECONDS);
                if (line == null) continue;
                if (SENTINEL.equals(line.trim())) break;
                sb.append(line);
            }
            boolean ok = sb.toString().contains("uid=0");
            if (!ok) Log.w(TAG, "su selftest failed via " + String.join(" ", argv) + " -> " + sb);
            return ok;
        } catch (Throwable t) {
            Log.w(TAG, "su start failed via " + String.join(" ", argv) + ": " + t);
            return false;
        }
    }

    private static void reset() {
        daemonOk = false;
        try {
            if (stdin != null) stdin.close();
        } catch (Throwable ignored) {
        }
        try {
            if (proc != null) proc.destroy();
        } catch (Throwable ignored) {
        }
        proc = null;
        stdin = null;
        lines = null;
        pump = null;
    }

    // ---------------------------------------------------------------- 降级路径

    private static String forkExec(String cmd) {
        Process p = null;
        try {
            p = new ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder(256);
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append('\n');
            }
            br.close();
            p.waitFor();
            return sb.toString();
        } catch (Throwable e) {
            Log.w(TAG, "forkExec failed: " + e);
            return "";
        } finally {
            if (p != null) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
