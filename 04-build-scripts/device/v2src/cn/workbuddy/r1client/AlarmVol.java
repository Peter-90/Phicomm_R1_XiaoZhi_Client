package cn.workbuddy.r1client;

import android.content.Context;
import android.media.AudioManager;
import android.os.IBinder;
import android.os.Parcel;
import android.os.SystemClock;
import android.util.Log;

/**
 * v1.3.246：响铃音量兜底。
 *
 * <p>需求（2026-10-26）：「闹钟要有音量设置兜底，防止静音了闹钟没声」，
 * 以及「看看系统带不带闹钟音量之类的可以直接用」。</p>
 *
 * <h3>★ 实测结论：系统有 STREAM_ALARM，但这台机器上它是个死通道</h3>
 * <p>2026-10-26 在 R1（Android 5.1.1 / API22）上：</p>
 * <pre>
 * dumpsys audio（起机时）       STREAM_ALARM Max 15 / Current 1（≈7%）
 *                              STREAM_MUSIC Max 15 / Current 6
 * 调 setStreamVolume(ALARM, …) 之后 dumpsys 里 STREAM_ALARM 仍然是 1 —— 改不动
 * 调 setStreamVolume(MUSIC, …) 之后读到 5/15，用户当场确认「音量是提到 5/15 了」
 * </pre>
 * <p>所以「给闹钟一个独立音量通道」这个想法在 R1 上不成立：ALARM 流既写不动、
 * 也喂不进声音（v1.3.246 曾专门用 {@code AudioTrack(STREAM_ALARM)} 直接放合成音，
 * 一写就 {@code AudioFlinger BUFFER TIMEOUT: remove(4098)}；v1.3.248 把合成提示音
 * 整个去掉后，这条通道连"绕路"的动机也没了）。
 * 剩下的唯一现实做法就是 —— <b>响铃前把媒体流抬上去，关掉后还原</b>。</p>
 *
 * <p>这也正好覆盖了用户真正担心的事：媒体音量被调成 0 时，闹钟响起来没声。
 * 因为抬的是同一条流，只要它在响，就一定有声音。</p>
 *
 * <p>★★★ <b>必须还原</b>：抬音量只是「这次的闹钟要听得见」，不是改用户设置。
 * 关闭闹钟 / 超时 / 响铃中被下一次打断，都会走 {@link #restore()} 写回原值；
     * 只有需要还原（{@code sMusicTouched}）才写，失败则保留快照供下次收尾重试。</p>
 */
final class AlarmVol {

    private static final String TAG = "R1AlarmVol";

    static final int STREAM_MUSIC = AudioManager.STREAM_MUSIC;   // 3
    static final int STREAM_ALARM = AudioManager.STREAM_ALARM;   // 4

    private static Context app;

    /** 本轮用户有效百分比、原始媒体档位和主增益；只用于临时响铃恢复。 */
    private static int sMusicOrig = -1;
    private static int sMusicStepOrig = -1;
    private static int sMasterOrig = -1;
    private static boolean sMusicTouched = false;
    private static int pendingNativeStep = -1;
    // 与 player FineVolume 同一次本机实测；两个 APK 各自观察 AudioFlinger。
    private static final double[] CURVE = {
        0.0, 0.0010000151814892888, 0.0027227362152189016,
        0.008760008960962296, 0.02385084331035614, 0.03704700618982315,
        0.05432539060711861, 0.0754227563738823, 0.10471338033676147,
        0.1535506695508957, 0.21318243443965912, 0.28375422954559326,
        0.3771129846572876, 0.48123106360435486, 0.6140952706336975,
        0.8161404728889465
    };

    private AlarmVol() {
    }

    static void init(Context c) {
        app = c.getApplicationContext();
    }

    private static AudioManager am() {
        return app == null ? null : (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
    }

    /** 0~100 百分比；拿不到返回 -1。 */
    static int get(int stream) {
        AudioManager a = am();
        if (a == null) {
            return -1;
        }
        try {
            int mx = a.getStreamMaxVolume(stream);
            if (mx <= 0) {
                return -1;
            }
            int cur = a.getStreamVolume(stream);
            if (cur < 0) {
                return -1;
            }
            return (int) (cur * 100.0f / mx + 0.5f);
        } catch (Throwable t) {
            Log.w(TAG, "get(" + stream + "): " + t);
            return -1;
        }
    }

    private static boolean set(int stream, int pct) {
        AudioManager a = am();
        if (a == null) {
            return false;
        }
        if (pct < 0) {
            pct = 0;
        }
        if (pct > 100) {
            pct = 100;
        }
        try {
            int mx = a.getStreamMaxVolume(stream);
            if (mx != 15 || stream != STREAM_MUSIC) {
                return false;
            }
            int idx = (int) (pct * mx / 100.0f + 0.5f);
            writeStep(a, idx);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "set(" + stream + "," + pct + "%): " + t);
            return false;
        }
    }

    private static void writeStep(AudioManager audio, int step) throws Exception {
        if (audio.getStreamVolume(STREAM_MUSIC) == step) return;
        audio.setStreamVolume(STREAM_MUSIC, step, 0);
        if (audio.getStreamVolume(STREAM_MUSIC) != step) {
            throw new IllegalStateException("系统档位回读不一致");
        }
        pendingNativeStep = step;
        settleNativeStep();
    }

    private static void settleNativeStep() throws Exception {
        if (pendingNativeStep < 0) return;
        awaitNativeStep(pendingNativeStep);
        pendingNativeStep = -1;
    }

    /** Android 5.1 IAudioFlinger 原生 Parcel，无 Java exception header；仅本机 output 2。 */
    private static void awaitNativeStep(int step) throws Exception {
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
        } finally {
            reply.recycle(); data.recycle();
        }
        long deadline = SystemClock.uptimeMillis() + 750L;
        double expected = CURVE[step];
        while (true) {
            data = Parcel.obtain(); reply = Parcel.obtain();
            try {
                data.writeInterfaceToken("android.media.IAudioFlinger");
                data.writeInt(STREAM_MUSIC); data.writeInt(2);
                if (!flinger.transact(14, data, reply, 0) || reply.dataAvail() != 4) {
                    throw new IllegalStateException("AudioFlinger 音量回读失败");
                }
                float value = reply.readFloat();
                if (Float.isNaN(value) || value < 0.0f || value > 1.0f) {
                    throw new IllegalStateException("AudioFlinger 音量无效");
                }
                if (Math.abs(value - expected) <= Math.max(1e-7, expected * 1e-5)) return;
            } finally {
                reply.recycle(); data.recycle();
            }
            if (SystemClock.uptimeMillis() >= deadline) {
                throw new IllegalStateException("底层音量回读超时（第 " + step + " 档）");
            }
            Thread.sleep(5L);
        }
    }

    /** Android 5.1 隐藏主音量接口；失败返回 -1，不能默认成 100 后丢失用户设置。 */
    private static int master() {
        try {
            int value = ((Integer) AudioManager.class.getMethod("getMasterVolume").invoke(am())).intValue();
            return value >= 0 && value <= 100 ? value : -1;
        } catch (Throwable t) {
            Log.w(TAG, "get master: " + t);
            return -1;
        }
    }

    private static boolean setMaster(int value) {
        try {
            AudioManager.class.getMethod("setMasterVolume", int.class, int.class)
                    .invoke(am(), Integer.valueOf(value), Integer.valueOf(0));
            return master() == value;
        } catch (Throwable t) {
            Log.w(TAG, "set master: " + t);
            return false;
        }
    }

    private static String failed(String message) {
        String error = "ERR " + message;
        Log.w(TAG, error);
        SessionLog.i("alarm vol: " + error);
        return error;
    }

    /** 响铃时设定媒体档位并取消主增益衰减；结束恢复首次快照，不改用户持久设置。 */
    static synchronized String guard(int pct) {
        try {
            settleNativeStep();
        } catch (Throwable t) {
            return failed("底层音量未确认，保留当前主增益和恢复快照: " + t);
        }
        int mu = get(STREAM_MUSIC);
        int gain = master();
        if (mu < 0 || gain < 0) {
            return failed("无法读取响铃前音量，未修改");
        }
        /* v1.3.253：语义从「至少抬到这个值」改成「**设成**这个值」（高了也要降）。
           用户要求：「音乐播放时响铃 ⇒ 暂停音乐，音量设到铃声音量」。
           媒体档位相等且主增益为 100% 才能跳过；否则细调衰减会让铃声偏小或静音。 */
        if (mu == pct) {
            if (gain == 100) {
                return "";
            }
        }
        if (!sMusicTouched) {
            sMusicStepOrig = am().getStreamVolume(STREAM_MUSIC);
            sMasterOrig = gain;
            // 专用 player 入口只读 FineVolume，不会反调 device 或抢占 AlarmVol 锁。
            sMusicOrig = PlayerBridge.readSystemVolume();
        }
        // 先记恢复责任，写入失败时仍保留快照，关铃后可以重试。
        sMusicTouched = true;
        if (mu != pct && !set(STREAM_MUSIC, pct)) {
            return failed("响铃媒体音量未确认，未提升主增益，保留快照待重试");
        }
        if (mu == pct && gain != 100) {
            try {
                // 档位缓存相等也可能有其他入口的下发尚未到达 Flinger。
                pendingNativeStep = am().getStreamVolume(STREAM_MUSIC);
                settleNativeStep();
            } catch (Throwable t) {
                return failed("底层音量未确认，未提升主增益，保留快照待重试: " + t);
            }
        }
        if (gain != 100 && !setMaster(100)) {
            return failed("响铃主增益设置失败");
        }
        int back = get(STREAM_MUSIC);
        String s = "媒体流 " + mu + "%→" + pct + "%（读回 " + back + "%），主增益 " + gain + "%→100%";
        Log.i(TAG, "guard: " + s);
        SessionLog.i("alarm vol guard: " + s);
        return s;
    }

    /** 响铃结束（关闭 / 超时 / 被打断）时还原。幂等。 */
    static synchronized String restore() {
        if (!sMusicTouched) {
            reset();
            return "";
        }
        try {
            // 超时后先等那次下发落地；不能把旧 native 值当成新命令已取消。
            settleNativeStep();
            AudioManager a = am();
            if (sMusicStepOrig > a.getStreamVolume(STREAM_MUSIC)) {
                if (sMasterOrig > master()) {
                    pendingNativeStep = a.getStreamVolume(STREAM_MUSIC);
                    settleNativeStep();
                }
                if (!setMaster(sMasterOrig)) throw new IllegalStateException("主增益还原失败");
                writeStep(a, sMusicStepOrig);
            } else {
                writeStep(a, sMusicStepOrig);
                if (!setMaster(sMasterOrig)) throw new IllegalStateException("主增益还原失败");
            }
        } catch (Throwable t) {
            Log.w(TAG, "restore music: " + t);
            return failed("音量还原未完成，保留当前主增益和快照待重试: " + t);
        }
        String s = "媒体流还原第 " + sMusicStepOrig + " 档，主增益 " + sMasterOrig + "%";
        reset();
        Log.i(TAG, "restore: " + s);
        SessionLog.i("alarm vol restore: " + s);
        return s;
    }

    /**
     * v1.3.253：<b>用户自己的音乐音量</b>（响铃设音量之前的原值；没动过就等于当前值）。
     *
     * <p>用途：响铃期间媒体流被设成了「闹钟音量」，播放界面不该跟着显示那个值 ——
     * 页面要的是「我的音乐音量」。device 在 status 里报这个，player 拿它覆盖音量显示。</p>
     */
    static synchronized int userMusic() {
        return sMusicTouched ? sMusicOrig : PlayerBridge.readSystemVolume();
    }

    private static void reset() {
        sMusicTouched = false;
        sMusicOrig = -1;
        sMusicStepOrig = -1;
        sMasterOrig = -1;
    }

    /**
     * 现在是不是还「欠着」一次还原（抬过且还没还回去）。
     *
     * <p>★ 这个判断不能省：歌一起来就不用再放提示音了，所以「还有没有声音」
     * 和「还需不需要收尾」是脱钩的 —— 用前者当还原条件会永远不成立，
     * 音量会一直停在抬高的档位（2026-10-26 试响后实测踩到）。</p>
     */
    static synchronized boolean isTouched() {
        return sMusicTouched;
    }

    /** 一行状态文本，给语音/页面报「现在音量多少」。 */
    static String desc() {
        int a = get(STREAM_ALARM);
        int m = get(STREAM_MUSIC);
        return "媒体流 " + (m < 0 ? "?" : m + "%")
                + "（系统闹钟流 " + (a < 0 ? "?" : a + "%") + "，本机写不动）";
    }
}
