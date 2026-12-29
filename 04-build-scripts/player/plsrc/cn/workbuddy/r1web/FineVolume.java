package cn.workbuddy.r1web;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.os.IBinder;
import android.os.Parcel;
import android.os.SystemClock;
import org.json.JSONObject;

/**
 * R1 的真实百分比音量：保留原 15 档锚点，在相邻档之间使用系统主增益衰减。
 * 曲线来自本机 2026-12-07 AudioFlinger 实测；只支持已校准的 15 档设备。
 * 主进程负责保存与启动恢复，音乐、TTS 和其他播放器共用系统主增益。
 */
public final class FineVolume {
    private static final String PREFS = "r1_fine_volume";
    private static final double[] CURVE = {
        0.0, 0.0010000151814892888, 0.0027227362152189016,
        0.008760008960962296, 0.02385084331035614, 0.03704700618982315,
        0.05432539060711861, 0.0754227563738823, 0.10471338033676147,
        0.1535506695508957, 0.21318243443965912, 0.28375422954559326,
        0.3771129846572876, 0.48123106360435486, 0.6140952706336975,
        0.8161404728889465
    };
    private static Context app;
    private static int pendingNativeStep = -1;

    private FineVolume() { }

    /** 只由主进程启动调用；档位已被外部改变时不恢复旧主增益。 */
    public static synchronized void init(Context context) {
        if (app != null) return;
        app = context.getApplicationContext();
        new IdleWatch().start();
        AudioManager audio = null;
        int oldStep = -1, oldMaster = -1;
        try {
            SharedPreferences prefs = preferences();
            int step = prefs.getInt("step", -1);
            int master = prefs.getInt("master", -1);
            if (step < 0 || step > 15 || master < 1 || master > 100) return;
            audio = calibratedAudio();
            oldStep = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
            if (oldStep != step) {
                Boot.log("fine volume restore skipped: stream changed " + step + " -> " + oldStep);
                return;
            }
            oldMaster = readMaster(audio);
            apply(audio, step, master);
            Boot.log("fine volume restored: step=" + step + " master=" + master);
        } catch (Throwable error) {
            String rollback = oldMaster >= 0 ? rollback(audio, oldStep, oldMaster, error) : "";
            Boot.log("ERR fine volume restore: " + reason(error) + rollback);
        }
    }

    /** 只观察本机播放器从播放转为空闲的几秒；每次停播最多校正一次，网页轮询不触发写入。 */
    private static final class IdleWatch extends Thread {
        private int idleTicks = -1;

        IdleWatch() {
            super("r1-volume-idle");
            setDaemon(true);
        }

        @Override public void run() {
            while (!isInterrupted()) {
                try {
                    Thread.sleep(750L);
                    sample();
                } catch (InterruptedException stop) {
                    return;
                } catch (Exception error) {
                    idleTicks = -1;
                    Boot.log("fine volume idle: " + reason(error));
                }
            }
        }

        void sample() throws Exception {
            AudioManager audio = audio();
            if (audio.isMusicActive()) {
                if (idleTicks >= 0 || PCtl.isPlaying()) idleTicks = 0;
                return;
            }
            if (idleTicks < 0 || ++idleTicks < 2) return;
            // 有的路由在待机后才漂移。回读仍正常时再观察几拍，不在空闲期一直纠偏。
            if (!observeIdle(audio) || idleTicks >= 6) idleTicks = -1;
        }
    }

    /** 仅当读数仍与已保存的细调一致时继续观察。失配只处理稳定偏高，不改主增益或偏好。 */
    private static boolean observeIdle(AudioManager audio) throws Exception {
        int step, master;
        synchronized (FineVolume.class) {
            SharedPreferences prefs = preferences();
            step = prefs.getInt("step", -1);
            master = prefs.getInt("master", -1);
            // 不把 1 档降至 0，避免无法区分临时降档与外部静音。
            if (step < 2 || step >= 15 || master <= 0 || master > 100
                    || !stillIdle(audio, step, master)) return false;
        }
        // 等待和回环 HTTP 都不持锁：闹钟进程可能反向读取播放器音量。
        int actual = awaitNativeStep(step);
        if (actual == step) return true;
        if (actual < step || Bt.a2dpConnected()) return false;
        String reply = Proxy.get("/api/alarm", 1200);
        if (reply == null) return false;
        JSONObject alarm = new JSONObject(reply);
        if (!alarm.optBoolean("ok", false) || alarm.optBoolean("ringVolOn", true)
                || !alarm.optString("ring", "?").isEmpty()) return false;
        synchronized (FineVolume.class) {
            if (Bt.a2dpConnected() || nativeStep(checkedOutput()) != actual
                    || !stillIdle(audio, step, master)) return false;
            sendStep(audio, step - 1);
            // 第一段确认期间用户可能恢复播放、静音或调档；不能再用旧目标覆盖。
            if (Bt.a2dpConnected() || nativeStep(checkedOutput()) != step - 1
                    || audio.isMusicActive() || readMaster(audio) != master) {
                Boot.log("fine volume idle: 路由、播放或增益已变化，停止校正");
                return false;
            }
            requireStep(audio, step - 1);
            sendStep(audio, step);
            Boot.log("fine volume idle: " + actual + " -> " + step);
            return false;
        }
    }

    private static boolean stillIdle(AudioManager audio, int step, int master) throws Exception {
        return pendingNativeStep < 0 && !audio.isMusicActive()
                && audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) == 15
                && preferences().getInt("step", -1) == step
                && preferences().getInt("master", -1) == master
                && readMaster(audio) == master && audio.getStreamVolume(AudioManager.STREAM_MUSIC) == step;
    }

    /** 读取当前系统档位与主增益并反解百分比；不写设置、不返回过期目标值。 */
    public static synchronized int percent() {
        if (pendingNativeStep >= 0) return -1;
        try {
            AudioManager audio = calibratedAudio();
            int step = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
            if (step < 0 || step > 15 || nativeStep(checkedOutput()) != step) return -1;
            double gain = CURVE[step] * readMaster(audio) / 100.0;
            if (gain <= CURVE[1]) return (int) Math.round(7.0 * gain / CURVE[1]);
            for (int upper = 2; upper <= 15; upper++) {
                if (gain <= CURVE[upper]) {
                    double mix = Math.log(gain / CURVE[upper - 1])
                            / Math.log(CURVE[upper] / CURVE[upper - 1]);
                    return (int) Math.round(anchor(upper - 1)
                            + mix * (anchor(upper) - anchor(upper - 1)));
                }
            }
            return 100;
        } catch (Throwable error) {
            return -1;
        }
    }

    /** 当前系统主增益（0..100）；反射接口不可用时返回 -1。 */
    public static synchronized int master() {
        try {
            return readMaster(audio());
        } catch (Throwable error) {
            return -1;
        }
    }

    /** 0..首档按幅度线性插值，其余相邻旧档位锚点之间按 dB 插值。 */
    public static synchronized String setPercent(int percent) {
        if (percent < 0 || percent > 100) return "ERR 音量需要 0~100";
        int step = 0, master = 100;
        if (percent > 0) {
            step = 1;
            while (anchor(step) < percent) step++;
            double gain;
            if (step == 1) {
                gain = CURVE[1] * percent / 7.0;
            } else {
                double mix = (percent - anchor(step - 1))
                        / (double) (anchor(step) - anchor(step - 1));
                gain = CURVE[step - 1] * Math.pow(CURVE[step] / CURVE[step - 1], mix);
            }
            master = Math.max(1, Math.min(100, (int) Math.round(100.0 * gain / CURVE[step])));
        }
        return change(step, master, true, "音量 " + percent + "%");
    }

    /** 原始档位入口：恢复主增益 100%，清除本模块的持久细调记录。 */
    public static synchronized String setStep(int step) {
        int bounded = Math.max(0, Math.min(15, step));
        return change(bounded, 100, false, "音量 " + anchor(bounded) + "%");
    }

    private static String change(int step, int master, boolean save, String label) {
        AudioManager audio;
        SharedPreferences prefs;
        int oldStep, oldMaster, savedStep, savedMaster;
        boolean hadStep, hadMaster;
        try {
            audio = calibratedAudio();
            oldStep = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
            oldMaster = readMaster(audio);
            prefs = preferences();
            hadStep = prefs.contains("step");
            hadMaster = prefs.contains("master");
            savedStep = prefs.getInt("step", -1);
            savedMaster = prefs.getInt("master", -1);
        } catch (Throwable error) {
            return failure(error, "");
        }
        boolean saving = false;
        try {
            apply(audio, step, master);
            SharedPreferences.Editor edit = prefs.edit();
            if (save) edit.putInt("step", step).putInt("master", master);
            else edit.remove("step").remove("master");
            saving = true;
            if (!edit.commit()) throw new IllegalStateException("音量保存失败");
            String result = "OK " + label;
            Boot.log(result + "（系统 " + step + "/15，主增益 " + master + "%）");
            return result;
        } catch (Throwable error) {
            String rollback = rollback(audio, oldStep, oldMaster, error);
            if (saving) {
                try {
                    SharedPreferences.Editor edit = prefs.edit();
                    if (hadStep) edit.putInt("step", savedStep); else edit.remove("step");
                    if (hadMaster) edit.putInt("master", savedMaster); else edit.remove("master");
                    if (!edit.commit()) throw new IllegalStateException("保存记录回滚失败");
                } catch (Throwable restoreError) {
                    rollback += "; 保存记录回滚失败: " + reason(restoreError);
                }
            }
            return failure(error, rollback);
        }
    }

    /** 先等待上次下发落地；降档必须观察到 Flinger 实际增益后才能抬主增益。 */
    private static void apply(AudioManager audio, int step, int master) throws Exception {
        confirmPendingStep();
        int current = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
        if (step > current) {
            if (master > readMaster(audio)) writeStep(audio, current);
            writeMaster(audio, master);
            writeStep(audio, step);
        } else {
            writeStep(audio, step);
            writeMaster(audio, master);
        }
        requireStep(audio, step);
        if (readMaster(audio) != master) {
            throw new IllegalStateException("音量最终回读不一致");
        }
    }

    private static void writeStep(AudioManager audio, int step) throws Exception {
        if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) == step) {
            int actual = awaitNativeStep(step);
            requireStep(audio, step);
            if (actual == step) return;
            // 同档写入可能被系统忽略。仅当整个等待期都稳定在更高的已知档位时，
            // 先降一档并确认，再恢复目标。静音、未知曲线或外部调档均不试探。
            if (step == 0 || actual < step) throw timeout(step);
            sendStep(audio, step - 1);
        }
        sendStep(audio, step);
    }

    private static void sendStep(AudioManager audio, int step) throws Exception {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, step, 0);
        pendingNativeStep = step;
        confirmPendingStep();
        requireStep(audio, step);
    }

    /** 等待期间的外部调档（尤其是静音）不能用旧音量覆盖。 */
    private static final class StepChanged extends IllegalStateException {
        StepChanged() { super("系统档位回读不一致"); }
    }

    private static void requireStep(AudioManager audio, int step) {
        if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) != step) {
            throw new StepChanged();
        }
    }

    /** 只有实际发出的命令可能晚到；超时后不得越过它去抬主增益。 */
    private static void confirmPendingStep() throws Exception {
        if (pendingNativeStep < 0) return;
        if (awaitNativeStep(pendingNativeStep) != pendingNativeStep) throw timeout(pendingNativeStep);
        pendingNativeStep = -1;
    }

    private static IllegalStateException timeout(int step) {
        return new IllegalStateException("底层音量回读超时（第 " + step + " 档）");
    }

    /** 命中即返回；超时只返回全程稳定的档位，波动或未校准的读数返回 -1。 */
    private static int awaitNativeStep(int step) throws Exception {
        IBinder flinger = checkedOutput();
        long deadline = SystemClock.uptimeMillis() + 750L;
        int stable = nativeStep(flinger);
        int current = stable;
        while (current != step && SystemClock.uptimeMillis() < deadline) {
            Thread.sleep(5L);
            current = nativeStep(flinger);
            if (current != stable) stable = -1;
        }
        return current == step ? step : stable;
    }

    /** Android 5.1 IAudioFlinger 原生 Parcel，无 Java exception header；仅本机 output 2。 */
    private static IBinder checkedOutput() throws Exception {
        IBinder flinger = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, "media.audio_flinger");
        if (flinger == null) throw new IllegalStateException("AudioFlinger 不可用");
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken("android.media.IAudioFlinger");
            data.writeInt(2);
            if (!flinger.transact(6, data, reply, 0) || reply.dataAvail() != 8 || reply.readLong() <= 0) {
                throw new IllegalStateException("已校准的音频输出 2 不可用");
            }
            return flinger;
        } finally {
            reply.recycle(); data.recycle();
        }
    }

    private static int nativeStep(IBinder flinger) throws Exception {
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken("android.media.IAudioFlinger");
            data.writeInt(AudioManager.STREAM_MUSIC); data.writeInt(2);
            if (!flinger.transact(14, data, reply, 0) || reply.dataAvail() != 4) {
                throw new IllegalStateException("AudioFlinger 音量回读失败");
            }
            float value = reply.readFloat();
            if (Float.isNaN(value) || value < 0.0f || value > 1.0f) {
                throw new IllegalStateException("AudioFlinger 音量无效");
            }
            for (int i = 0; i < CURVE.length; i++) {
                if (Math.abs(value - CURVE[i]) <= Math.max(1e-7, CURVE[i] * 1e-5)) return i;
            }
            return -1;
        } finally {
            reply.recycle(); data.recycle();
        }
    }

    private static void writeMaster(AudioManager audio, int master) throws Exception {
        if (readMaster(audio) != master) {
            AudioManager.class.getMethod("setMasterVolume", int.class, int.class)
                    .invoke(audio, Integer.valueOf(master), Integer.valueOf(0));
        }
        if (readMaster(audio) != master) throw new IllegalStateException("主增益回读不一致");
    }

    private static int readMaster(AudioManager audio) throws Exception {
        int value = ((Number) AudioManager.class.getMethod("getMasterVolume").invoke(audio)).intValue();
        if (value < 0 || value > 100) throw new IllegalStateException("主增益读数无效: " + value);
        return value;
    }

    private static AudioManager calibratedAudio() throws Exception {
        AudioManager audio = audio();
        if (audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) != 15) {
            throw new IllegalStateException("本细调曲线仅支持已校准的 15 档 R1");
        }
        // 写接口缺失时，在任何系统修改之前明确失败；不回退到假百分比。
        AudioManager.class.getMethod("setMasterVolume", int.class, int.class);
        return audio;
    }

    private static AudioManager audio() {
        AudioManager audio = (AudioManager) context().getSystemService(Context.AUDIO_SERVICE);
        if (audio == null) throw new IllegalStateException("拿不到 AudioManager");
        return audio;
    }

    private static Context context() {
        Context context = app != null ? app : Boot.app;
        if (context == null) throw new IllegalStateException("player 尚未初始化");
        return context;
    }

    private static SharedPreferences preferences() {
        return context().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static int anchor(int step) {
        return Math.round(step * 100.0f / 15);
    }

    private static String rollback(AudioManager audio, int step, int master, Throwable cause) {
        try {
            if (pendingNativeStep >= 0) {
                // 旧 native 值不能证明队列里的新档位已取消；只允许进一步衰减。
                writeMaster(audio, Math.min(readMaster(audio), master));
                return "; 底层下发尚未确认，保留较低主增益，未回滚档位；请重试";
            }
            if (cause instanceof StepChanged) return "; 档位已变化，保留当前设置";
            if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) == step && readMaster(audio) == master) {
                return "; 系统档位与主增益未变化";
            }
            apply(audio, step, master);
            return "; 已回滚原音量";
        } catch (Throwable error) {
            return "; 音量回滚失败: " + reason(error);
        }
    }

    private static String failure(Throwable error, String rollback) {
        String message = "ERR 音量设置失败: " + reason(error) + rollback;
        Boot.log(message);
        return message;
    }

    private static String reason(Throwable error) {
        while (error.getCause() != null) error = error.getCause();
        return error.toString();
    }
}
