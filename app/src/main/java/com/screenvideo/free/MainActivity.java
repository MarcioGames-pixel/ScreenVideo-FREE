package com.screenvideo.free;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;
import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/* Legacy video-only recorder. Root is required for system-screen capture. */
public class MainActivity extends Activity {
    private static final String DONE = "__SV_DONE__";
    private static final int C_READY = 0xFFFFD93B; // yellow
    private static final int C_REC = 0xFFFF4D6D;   // red/pink
    private static final int C_OK = 0xFF4CE08A;    // green
    private static final int C_ERR = 0xFFFF9248;   // orange
    private static final int C_BUSY = 0xFF5CC8FF;  // light blue
    private static final int C_TEXT = 0xFF2B0A4A;  // dark purple
    private static final long MAX_RAW_BYTES = 1500L * 1024L * 1024L;

    private TextView status;
    private TextView details;
    private Button recordButton;
    private Button testButton;
    private volatile boolean recording = false;
    private volatile boolean ffmpegReady = false;
    private Thread captureThread;
    private File outputDir, outputVideo, rawFile, ffmpegBin;
    private int width = 480, height = 800, sdk = 3, frameCount = 0;
    private int fbVisW, fbVisH, fbStrideBytes, fbBpp;
    private Process suProc, recProc;
    private DataOutputStream suIn, recIn;
    private BufferedReader suOut;
    private final Handler handler = new Handler();
    private long startTime;

    public void onCreate(Bundle state) {
        super.onCreate(state);
        try { sdk = Integer.parseInt(Build.VERSION.SDK); } catch (Exception ignored) {}
        setContentView(R.layout.activity_main);
        status = (TextView)findViewById(R.id.status);
        details = (TextView)findViewById(R.id.preview);
        recordButton = (Button)findViewById(R.id.record);
        testButton = (Button)findViewById(R.id.test);
        try {
            width = getWindowManager().getDefaultDisplay().getWidth();
            height = getWindowManager().getDefaultDisplay().getHeight();
        } catch (Exception ignored) {}
        testButton.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { testRoot(); }
        });
        findViewById(R.id.settings).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showSettings(); }
        });
        recordButton.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { if (recording) stopRecording(); else startRecording(); }
        });
        initPaths();
        // Extract FFmpeg off the UI thread (9 MB) and without needing root.
        new Thread(new Runnable() { public void run() { extractFFmpeg(); } }, "ScreenVideoFFmpegSetup").start();
        setState("READY - ANDROID " + sdk, C_READY);
        details.setText(width + " x " + height + "\nSilent video - root required\nGames: device support required");
    }

    private void initPaths() {
        outputDir = new File(Environment.getExternalStorageDirectory(), "ScreenVideo");
        if (!outputDir.exists()) outputDir.mkdirs();
    }

    private void setState(final String text, final int color) {
        runOnUiThread(new Runnable() {
            public void run() {
                status.setText(text);
                status.setTextColor(C_TEXT);
                status.setBackgroundColor(color);
            }
        });
    }

    private void setDetails(final String text) {
        runOnUiThread(new Runnable() { public void run() { details.setText(text); } });
    }

    private void extractFFmpeg() {
        try {
            ffmpegBin = new File(getFilesDir(), "ffmpeg");
            if (!ffmpegBin.exists() || ffmpegBin.length() < 100000) {
                InputStream in = getAssets().open("ffmpeg");
                FileOutputStream out = new FileOutputStream(ffmpegBin);
                byte[] b = new byte[8192]; int n;
                while ((n = in.read(b)) > 0) out.write(b, 0, n);
                out.close(); in.close();
            }
            // The app owns this file, so no root is needed to mark it executable.
            Runtime.getRuntime().exec(new String[] { "chmod", "755", ffmpegBin.getAbsolutePath() }).waitFor();
            ffmpegReady = ffmpegBin.length() > 100000;
        } catch (Exception e) { setState("FFmpeg setup failed: " + e.getMessage(), C_ERR); }
    }

    // ---------- persistent root shell (one su for the whole session) ----------

    private synchronized String suRun(String cmd) throws Exception {
        if (suProc == null) {
            suProc = Runtime.getRuntime().exec("su");
            suIn = new DataOutputStream(suProc.getOutputStream());
            suOut = new BufferedReader(new InputStreamReader(suProc.getInputStream()));
        }
        try {
            suIn.writeBytes("(" + cmd + ") 2>&1\necho " + DONE + "\n");
            suIn.flush();
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = suOut.readLine()) != null) {
                if (line.indexOf(DONE) >= 0) break;
                sb.append(line).append('\n');
            }
            if (line == null) throw new Exception("su closed - root permission denied?");
            return sb.toString();
        } catch (Exception e) {
            closeSu();
            throw e;
        }
    }

    private synchronized void closeSu() {
        try { if (suIn != null) { suIn.writeBytes("exit\n"); suIn.flush(); } } catch (Exception ignored) {}
        try { if (suProc != null) suProc.destroy(); } catch (Exception ignored) {}
        suProc = null; suIn = null; suOut = null;
    }

    private int suExit(String cmd, StringBuilder out) throws Exception {
        String r = suRun(cmd + "; echo __SV_EXIT:$?");
        int m = r.lastIndexOf("__SV_EXIT:");
        if (m < 0) return 127;
        if (out != null) out.append(r.substring(0, m));
        int s = m + 10, e = r.indexOf('\n', s);
        if (e < 0) e = r.length();
        try { return Integer.parseInt(r.substring(s, e).trim()); } catch (Exception x) { return 127; }
    }

    // ---------- diagnostics ----------

    private void testRoot() {
        final String displayInfo = "DISPLAY CHECK\n"
                + "Resolution: " + width + " x " + height + "\n"
                + "Android API: " + sdk + "\n"
                + "Capture mode: " + (sdk >= 19 ? "screenrecord (Android 4.4+)" : "framebuffer (Android 1.5-4.3)")
                + "\n\nChecking root and capture device...";
        details.setText(displayInfo);
        setState("CHECKING DISPLAY...", C_BUSY);
        testButton.setEnabled(false);
        new Thread(new Runnable() {
            public void run() {
                String result;
                boolean ok = true;
                try {
                    result = suRun("id; ls -l /dev/graphics/fb0; ls -l /system/bin/screenrecord");
                    if (result.trim().length() == 0) {
                        ok = false;
                        result = "No output. Root may be unavailable or permission was denied.";
                    }
                    if (sdk < 19) {
                        try {
                            readFbInfo();
                            result += "\nFramebuffer: " + fbVisW + "x" + fbVisH + ", " + fbBpp
                                    + " bpp, stride " + fbStrideBytes + " bytes, format " + pixFmt();
                        } catch (Exception e) { result += "\nFramebuffer info failed: " + e.getMessage(); }
                    }
                } catch (Exception e) {
                    ok = false;
                    result = "Root check failed: " + e.getMessage();
                }
                final String text = displayInfo + "\n\nROOT / CAPTURE DIAGNOSTICS\n" + result;
                final boolean good = ok;
                runOnUiThread(new Runnable() {
                    public void run() {
                        testButton.setEnabled(true);
                        details.setText(text);
                    }
                });
                setState(good ? "DISPLAY CHECK FINISHED" : "ROOT CHECK FAILED", good ? C_OK : C_ERR);
            }
        }, "ScreenVideoDisplayCheck").start();
    }

    // ---------- start / stop ----------

    private void startRecording() {
        if (recording) return;
        initPaths();
        if (!outputDir.exists() && !outputDir.mkdirs()) {
            setState("ERROR: cannot create /sdcard/ScreenVideo", C_ERR); return;
        }
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        outputVideo = new File(outputDir, "ScreenVideo_" + stamp + ".mp4");
        rawFile = new File(outputDir, ".capture_" + stamp + ".raw");
        frameCount = 0;
        if (sdk >= 19) startKitKatRecording(); else startLegacyRecording();
    }

    private void beginUi(String modeText, String detailText) {
        recording = true;
        startTime = System.currentTimeMillis();
        recordButton.setEnabled(true);
        recordButton.setText("STOP & SAVE");
        setState(modeText, C_REC);
        details.setText(detailText);
        handler.postDelayed(ticker, 1000);
    }

    private final Runnable ticker = new Runnable() {
        public void run() {
            if (!recording) return;
            // screenrecord stops by itself after 3 minutes: finalize automatically.
            if (sdk >= 19 && recProc != null && hasExited(recProc)) { stopRecording(); return; }
            long s = (System.currentTimeMillis() - startTime) / 1000;
            setState("REC  " + two(s / 60) + ":" + two(s % 60), C_REC);
            handler.postDelayed(this, 1000);
        }
    };

    private static String two(long v) { return v < 10 ? "0" + v : String.valueOf(v); }

    private static boolean hasExited(Process p) {
        try { p.exitValue(); return true; } catch (IllegalThreadStateException e) { return false; }
    }

    private static boolean waitExit(Process p, int ms) {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            if (hasExited(p)) return true;
            try { Thread.sleep(100); } catch (InterruptedException e) { return false; }
        }
        return hasExited(p);
    }

    // Android 4.4: screenrecord runs in the FOREGROUND of its own su process.
    // (The old version ran it with '&' and then closed su, which killed it
    // and left a 0-byte file.)
    private void startKitKatRecording() {
        recordButton.setEnabled(false);
        setState("STARTING...", C_BUSY);
        new Thread(new Runnable() {
            public void run() {
                try {
                    final File log = new File(outputDir, "screenrecord.log");
                    if (outputVideo.exists()) outputVideo.delete();
                    recProc = Runtime.getRuntime().exec("su");
                    recIn = new DataOutputStream(recProc.getOutputStream());
                    recIn.writeBytes("screenrecord --bit-rate 4000000 '" + outputVideo.getAbsolutePath()
                            + "' > '" + log.getAbsolutePath() + "' 2>&1\nexit\n");
                    recIn.flush();
                    Thread.sleep(1500);
                    if (hasExited(recProc)) {
                        finishFailure("screenrecord did not start.\n" + readTail(log, 400));
                        return;
                    }
                    runOnUiThread(new Runnable() {
                        public void run() {
                            beginUi("REC  00:00", "Video only - MP4/H.264\n/sdcard/ScreenVideo\n(Android limit: 3 min per clip)");
                        }
                    });
                } catch (Exception e) { finishFailure("START ERROR: " + e.getMessage()); }
            }
        }, "ScreenVideoStart").start();
    }

    private void startLegacyRecording() {
        beginUi("REC  00:00", "Capturing framebuffer\nKeep the VM visible");
        captureThread = new Thread(new Runnable() { public void run() { captureFrames(); } }, "ScreenVideoFrames");
        captureThread.start();
    }

    private void stopRecording() {
        if (!recording) return;
        recording = false;
        handler.removeCallbacks(ticker);
        recordButton.setEnabled(false);
        if (sdk >= 19) {
            setState("FINALIZING VIDEO...", C_BUSY);
            new Thread(new Runnable() {
                public void run() {
                    try {
                        killScreenrecord();
                        if (recProc != null && !waitExit(recProc, 10000)) {
                            killScreenrecord();
                            if (!waitExit(recProc, 5000)) {
                                suRun("killall -9 screenrecord");
                                finishFailure("screenrecord did not stop in time; the video may be incomplete.");
                                return;
                            }
                        }
                        Thread.sleep(500);
                        validateVideo(outputVideo, 0, new File(outputDir, "screenrecord.log"));
                    } catch (Exception e) { finishFailure("Could not stop screenrecord: " + e.getMessage()); }
                }
            }, "ScreenVideoStop").start();
        } else {
            setState("PROCESSING FRAMES...", C_BUSY);
        }
    }

    // Sends SIGINT so screenrecord writes the MP4 index and closes the file.
    private void killScreenrecord() throws Exception {
        String ps = suRun("ps");
        StringBuilder kill = new StringBuilder();
        String[] lines = ps.split("\n");
        for (int i = 0; i < lines.length; i++) {
            String l = lines[i].trim();
            if (l.endsWith("screenrecord")) {
                String[] t = l.split("\\s+");
                if (t.length > 1) kill.append("kill -2 ").append(t[1]).append("; ");
            }
        }
        if (kill.length() > 0) suRun(kill.toString()); else suRun("killall -2 screenrecord");
    }

    // ---------- legacy framebuffer capture (Android 1.5 - 4.3) ----------

    private static int[] firstInts(String s, int n) {
        int[] r = new int[n];
        int idx = 0, i = 0;
        while (i < s.length() && idx < n) {
            if (Character.isDigit(s.charAt(i))) {
                int v = 0;
                while (i < s.length() && Character.isDigit(s.charAt(i))) { v = v * 10 + (s.charAt(i) - '0'); i++; }
                r[idx++] = v;
            } else i++;
        }
        return r;
    }

    private void readFbInfo() throws Exception {
        String r = suRun("echo VS=`cat /sys/class/graphics/fb0/virtual_size`; "
                + "echo BPP=`cat /sys/class/graphics/fb0/bits_per_pixel`; "
                + "echo STR=`cat /sys/class/graphics/fb0/stride`; "
                + "echo MOD=`cat /sys/class/graphics/fb0/modes`");
        int[] vs = new int[2], mod = new int[2];
        int bpp = 0, stride = 0;
        String[] lines = r.split("\n");
        for (int i = 0; i < lines.length; i++) {
            String l = lines[i].trim();
            if (l.startsWith("VS=")) vs = firstInts(l.substring(3), 2);
            else if (l.startsWith("BPP=")) bpp = firstInts(l.substring(4), 1)[0];
            else if (l.startsWith("STR=")) stride = firstInts(l.substring(4), 1)[0];
            else if (l.startsWith("MOD=")) mod = firstInts(l.substring(4), 2);
        }
        fbBpp = bpp > 0 ? bpp : 16;
        fbVisW = mod[0] > 0 ? mod[0] : width;
        fbVisH = mod[1] > 0 ? mod[1] : height;
        int bytesPx = fbBpp / 8;
        fbStrideBytes = stride > 0 ? stride : (vs[0] > 0 ? vs[0] : fbVisW) * bytesPx;
        if (fbStrideBytes < fbVisW * bytesPx) fbStrideBytes = fbVisW * bytesPx;
    }

    private String pixFmt() {
        if (fbBpp == 16) return "rgb565le";
        if (fbBpp == 24) return "rgb24";
        boolean swap = getSharedPreferences("sv", 0).getBoolean("swaprb", false);
        return swap ? "rgba" : "bgra";
    }

    private void captureFrames() {
        String err = null;
        long t0 = System.currentTimeMillis();
        try {
            readFbInfo();
            final long frameBytes = (long)fbStrideBytes * (long)fbVisH;
            setDetails("Capturing " + fbVisW + " x " + fbVisH + " (" + fbBpp + " bpp)\nKeep the VM visible");
            suRun("rm -f '" + rawFile.getAbsolutePath() + "'");
            long next = System.currentTimeMillis();
            t0 = next;
            while (recording) {
                // All frames are appended to ONE raw file, so FFmpeg can read it directly.
                suRun("dd if=/dev/graphics/fb0 bs=" + frameBytes + " count=1 2>/dev/null >> '"
                        + rawFile.getAbsolutePath() + "'");
                long len = rawFile.length();
                if (len >= (long)(frameCount + 1) * frameBytes) frameCount++;
                else {
                    if (frameCount == 0) throw new Exception("Framebuffer read failed; check root and device support.");
                    break; // partial frame: keep what we have
                }
                if (len > MAX_RAW_BYTES) { err = "Size limit reached; saving what was captured."; break; }
                next += 200;
                long wait = next - System.currentTimeMillis();
                if (wait > 0) Thread.sleep(wait);
            }
        } catch (Exception e) {
            err = e.getMessage();
        }
        recording = false;
        handler.removeCallbacks(ticker);
        if (frameCount > 0) {
            double secs = Math.max(0.2, (System.currentTimeMillis() - t0) / 1000.0);
            double fps = Math.min(30.0, Math.max(1.0, frameCount / secs));
            convertFrames(fps);
        } else {
            suSilent("rm -f '" + rawFile.getAbsolutePath() + "'");
            finishFailure(err != null ? err : "No frames captured; no video was saved.");
        }
    }

    private void suSilent(String cmd) { try { suRun(cmd); } catch (Exception ignored) {} }

    private void convertFrames(double fps) {
        setState("ENCODING MP4... (" + frameCount + " frames)", C_BUSY);
        File log = new File(outputDir, "ffmpeg.log");
        try {
            for (int i = 0; i < 150 && !ffmpegReady; i++) Thread.sleep(100);
            if (!ffmpegReady) throw new Exception("FFmpeg is not ready (extraction failed).");
            int bytesPx = fbBpp / 8;
            int strideW = fbStrideBytes / bytesPx;
            int evenW = fbVisW & ~1, evenH = fbVisH & ~1;
            String fpsStr = String.format(Locale.US, "%.3f", fps);
            String base = ffmpegBin.getAbsolutePath() + " -y -f rawvideo -pixel_format " + pixFmt()
                    + " -video_size " + strideW + "x" + fbVisH + " -framerate " + fpsStr
                    + " -i '" + rawFile.getAbsolutePath() + "'"
                    + " -vf crop=" + evenW + ":" + evenH + ":0:0 -an ";
            int code = suExit(base + "-c:v libx264 -preset ultrafast -pix_fmt yuv420p -movflags +faststart '"
                    + outputVideo.getAbsolutePath() + "' > '" + log.getAbsolutePath() + "' 2>&1", null);
            if (code != 0 || !outputVideo.exists() || outputVideo.length() <= 1024) {
                // Fallback encoder in case this FFmpeg build has no libx264.
                suSilent("rm -f '" + outputVideo.getAbsolutePath() + "'");
                code = suExit(base + "-c:v mpeg4 -q:v 3 -pix_fmt yuv420p '"
                        + outputVideo.getAbsolutePath() + "' >> '" + log.getAbsolutePath() + "' 2>&1", null);
            }
            suSilent("rm -f '" + rawFile.getAbsolutePath() + "'");
            validateVideo(outputVideo, code, log);
        } catch (Exception e) {
            suSilent("rm -f '" + rawFile.getAbsolutePath() + "'");
            finishFailure("MP4 conversion failed: " + e.getMessage());
        }
    }

    // ---------- result handling ----------

    private void validateVideo(final File file, final int exitCode, final File log) {
        final boolean valid = exitCode == 0 && file != null && file.exists() && file.length() > 1024;
        if (!valid && file != null && file.exists()) file.delete();
        final String tail = valid ? "" : readTail(log, 500);
        runOnUiThread(new Runnable() {
            public void run() {
                recording = false;
                recordButton.setEnabled(true);
                recordButton.setText("START RECORDING");
                if (valid) {
                    setState("VIDEO SAVED - " + (file.length() / 1024) + " KB", C_OK);
                    details.setText(file.getAbsolutePath() + "\nVideo only" + (frameCount > 0 ? " - " + frameCount + " frames" : ""));
                    Toast.makeText(MainActivity.this, "Video saved", Toast.LENGTH_LONG).show();
                } else {
                    setState("ERROR - NO VALID VIDEO", C_ERR);
                    details.setText("Empty/invalid output was deleted. Check root access and try again.\n\n" + tail);
                }
            }
        });
    }

    private void finishFailure(final String message) {
        runOnUiThread(new Runnable() {
            public void run() {
                recording = false;
                handler.removeCallbacks(ticker);
                recordButton.setEnabled(true);
                recordButton.setText("START RECORDING");
                setState("RECORDING FAILED", C_ERR);
                details.setText(message);
            }
        });
    }

    private String readTail(File file, int max) {
        try {
            if (file == null || !file.exists()) return "";
            RandomAccessFile f = new RandomAccessFile(file, "r");
            long len = f.length();
            int n = (int)Math.min(len, (long)max);
            f.seek(len - n);
            byte[] b = new byte[n];
            f.readFully(b);
            f.close();
            return new String(b).replace('\r', '\n').trim();
        } catch (Exception e) { return ""; }
    }

    private void showSettings() {
        new AlertDialog.Builder(this).setTitle("ScreenVideo FREE - Legacy")
                .setMessage("Android 4.4: root screenrecord command.\n"
                        + "Android 1.5-4.3: root framebuffer + bundled FFmpeg.\n"
                        + "Video only; no system audio or microphone.\n"
                        + "Framebuffer formats vary by device.\n"
                        + "If the colors look wrong (red and blue swapped), tap SWAP RED/BLUE and record again.\n"
                        + "Output: /sdcard/ScreenVideo/")
                .setNeutralButton("SWAP RED/BLUE", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        boolean now = !getSharedPreferences("sv", 0).getBoolean("swaprb", false);
                        getSharedPreferences("sv", 0).edit().putBoolean("swaprb", now).commit();
                        Toast.makeText(MainActivity.this, now ? "Color order: RGBA" : "Color order: BGRA", Toast.LENGTH_SHORT).show();
                    }
                })
                .setPositiveButton("OK", null).show();
    }

    protected void onDestroy() {
        recording = false;
        handler.removeCallbacks(ticker);
        closeSu();
        super.onDestroy();
    }
}
