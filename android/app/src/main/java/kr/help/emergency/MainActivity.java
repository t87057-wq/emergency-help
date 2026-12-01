package kr.help.emergency;

import android.Manifest;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Telephony;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.telephony.SmsManager;
import android.telephony.SmsMessage;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.util.ArrayList;

public class MainActivity extends Activity {
    private static final String SENT = "kr.help.emergency.SENT";
    private WebView web;
    private LocationManager lm;
    private Location best;
    private final Handler ui = new Handler(Looper.getMainLooper());

    /* 음성 */
    private SpeechRecognizer sr;
    private boolean voiceOn = false;

    /* 자동 감지 */
    private SensorManager sm;
    private boolean fallOn = false;
    private long impactAt = 0, stillSince = 0, lastFall = 0;

    private final LocationListener locL = new LocationListener() {
        @Override public void onLocationChanged(Location l) {
            if (best == null || l.getTime() >= best.getTime() - 20000 || l.getAccuracy() < best.getAccuracy()) best = l;
        }
        @Override public void onStatusChanged(String p, int s, Bundle b) {}
        @Override public void onProviderEnabled(String p) {}
        @Override public void onProviderDisabled(String p) {}
    };

    private final BroadcastReceiver sentRcv = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            boolean ok = getResultCode() == Activity.RESULT_OK;
            js("window.onSmsPart && window.onSmsPart(" + ok + ")");
        }
    };

    private final BroadcastReceiver inRcv = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            try {
                SmsMessage[] msgs = Telephony.Sms.Intents.getMessagesFromIntent(i);
                if (msgs == null || msgs.length == 0) return;
                StringBuilder body = new StringBuilder();
                for (SmsMessage m : msgs) body.append(m.getMessageBody());
                String from = msgs[0].getOriginatingAddress();
                js("window.onGuardianReply && window.onGuardianReply(" + q(from) + "," + q(body.toString()) + ")");
            } catch (Exception e) { }
        }
    };

    private final SensorEventListener sensL = new SensorEventListener() {
        @Override public void onAccuracyChanged(Sensor s, int a) {}
        @Override public void onSensorChanged(SensorEvent e) {
            float x = e.values[0], y = e.values[1], z = e.values[2];
            double g = Math.sqrt(x * x + y * y + z * z);
            long now = System.currentTimeMillis();
            if (g > 30.0) { impactAt = now; stillSince = 0; return; }
            if (impactAt == 0) return;
            if (now - impactAt > 10000) { impactAt = 0; stillSince = 0; return; }
            if (Math.abs(g - 9.8) < 1.5) {
                if (stillSince == 0) stillSince = now;
                else if (now - stillSince >= 3000 && now - lastFall > 30000) {
                    lastFall = now; impactAt = 0; stillSince = 0;
                    js("window.onFall && window.onFall()");
                }
            } else {
                stillSince = 0;
            }
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        sm = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        web = new WebView(this);
        setContentView(web);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, String url) {
                if (url.startsWith("file:")) return false;
                try {
                    Intent it;
                    if (url.startsWith("tel:")) it = new Intent(Intent.ACTION_DIAL, Uri.parse(url));
                    else it = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                    startActivity(it);
                } catch (Exception e) { }
                return true;
            }
        });
        IntentFilter f1 = new IntentFilter(SENT);
        IntentFilter f2 = new IntentFilter("android.provider.Telephony.SMS_RECEIVED");
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(sentRcv, f1, Context.RECEIVER_NOT_EXPORTED);
            registerReceiver(inRcv, f2, "android.permission.BROADCAST_SMS", null, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(sentRcv, f1);
            registerReceiver(inRcv, f2, "android.permission.BROADCAST_SMS", null);
        }
        startLoc();
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override protected void onDestroy() {
        try { unregisterReceiver(sentRcv); } catch (Exception e) { }
        try { unregisterReceiver(inRcv); } catch (Exception e) { }
        try { lm.removeUpdates(locL); } catch (Exception e) { }
        doStopVoice();
        doStopFall();
        super.onDestroy();
    }

    @Override protected void onResume() {
        super.onResume();
        startLoc();
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        startLoc();
        if (code == 2 && res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) doStartVoice();
    }

    private boolean has(String p) { return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED; }

    private void startLoc() {
        if (!has(Manifest.permission.ACCESS_FINE_LOCATION)) return;
        try {
            lm.removeUpdates(locL);
            for (String p : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
                if (lm.isProviderEnabled(p)) {
                    lm.requestLocationUpdates(p, 2000, 0, locL);
                    Location l = lm.getLastKnownLocation(p);
                    if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
                }
            }
        } catch (Exception e) { }
    }

    private static String q(String s) {
        if (s == null) s = "";
        return "'" + s.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "\\n").replace("\r", "") + "'";
    }

    private void js(final String code) {
        ui.post(new Runnable() { @Override public void run() { web.evaluateJavascript(code, null); } });
    }

    /* ===== 음성 인식 (앱이 켜져 있는 동안) ===== */
    private void doStartVoice() {
        if (voiceOn) return;
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { js("window.onVoiceState && window.onVoiceState('unavailable')"); return; }
        if (!has(Manifest.permission.RECORD_AUDIO)) { requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 2); return; }
        voiceOn = true;
        sr = SpeechRecognizer.createSpeechRecognizer(this);
        sr.setRecognitionListener(new RecognitionListener() {
            @Override public void onReadyForSpeech(Bundle p) {}
            @Override public void onBeginningOfSpeech() {}
            @Override public void onRmsChanged(float v) {}
            @Override public void onBufferReceived(byte[] b) {}
            @Override public void onEndOfSpeech() {}
            @Override public void onEvent(int t, Bundle p) {}
            @Override public void onError(int e) { again(e == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ? 1500 : 500); }
            @Override public void onPartialResults(Bundle r) { push(r); }
            @Override public void onResults(Bundle r) { push(r); again(300); }
            private void push(Bundle r) {
                ArrayList<String> l = r == null ? null : r.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                if (l == null) return;
                StringBuilder sb = new StringBuilder();
                for (String s : l) sb.append(s).append(' ');
                js("window.onVoice && window.onVoice(" + q(sb.toString()) + ")");
            }
        });
        listen();
    }

    private void again(long ms) {
        if (!voiceOn) return;
        ui.postDelayed(new Runnable() { @Override public void run() { listen(); } }, ms);
    }

    private void listen() {
        if (!voiceOn || sr == null) return;
        try {
            Intent it = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            it.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            it.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR");
            it.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
            sr.startListening(it);
        } catch (Exception e) { again(1500); }
    }

    private void doStopVoice() {
        voiceOn = false;
        if (sr != null) {
            try { sr.cancel(); sr.destroy(); } catch (Exception e) { }
            sr = null;
        }
    }

    /* ===== 넘어짐·충격 감지 ===== */
    private void doStartFall() {
        if (fallOn) return;
        Sensor a = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (a == null) return;
        fallOn = true; impactAt = 0; stillSince = 0;
        sm.registerListener(sensL, a, SensorManager.SENSOR_DELAY_GAME);
    }

    private void doStopFall() {
        if (!fallOn) return;
        fallOn = false;
        try { sm.unregisterListener(sensL); } catch (Exception e) { }
    }

    /* ===== 웹 화면에서 부르는 기능 ===== */
    public class Bridge {
        @JavascriptInterface public String getLoc() {
            Location l = best;
            if (l == null) return "";
            return l.getLatitude() + "," + l.getLongitude() + "," + Math.round(l.getAccuracy()) + "," + l.getTime();
        }
        @JavascriptInterface public boolean hasLoc() { return has(Manifest.permission.ACCESS_FINE_LOCATION); }
        @JavascriptInterface public boolean hasSms() { return has(Manifest.permission.SEND_SMS); }

        @JavascriptInterface public void askPerms() {
            ui.post(new Runnable() { @Override public void run() {
                ArrayList<String> need = new ArrayList<String>();
                String[] all = {Manifest.permission.SEND_SMS, Manifest.permission.RECEIVE_SMS, Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION};
                for (String p : all) if (!has(p)) need.add(p);
                if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), 1);
                else startLoc();
            } });
        }

        /* 문자 보내기: 보낼 조각 수를 돌려줘요. 허용이 없으면 -1 */
        @JavascriptInterface public int sms(String numsCsv, String msg) {
            if (!has(Manifest.permission.SEND_SMS)) return -1;
            int total = 0;
            try {
                SmsManager m = Build.VERSION.SDK_INT >= 31 ? getSystemService(SmsManager.class) : SmsManager.getDefault();
                ArrayList<String> parts = m.divideMessage(msg);
                for (String n : numsCsv.split(",")) {
                    n = n.trim();
                    if (n.length() == 0) continue;
                    ArrayList<PendingIntent> sent = new ArrayList<PendingIntent>();
                    for (int i = 0; i < parts.size(); i++) {
                        Intent it = new Intent(SENT).setPackage(getPackageName());
                        sent.add(PendingIntent.getBroadcast(MainActivity.this, 0, it, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
                    }
                    m.sendMultipartTextMessage(n, null, parts, sent, null);
                    total += parts.size();
                }
            } catch (Exception e) {
                return total > 0 ? total : 0;
            }
            return total;
        }

        @JavascriptInterface public void startVoice() { ui.post(new Runnable() { @Override public void run() { doStartVoice(); } }); }
        @JavascriptInterface public void stopVoice() { ui.post(new Runnable() { @Override public void run() { doStopVoice(); } }); }
        @JavascriptInterface public void startFall() { ui.post(new Runnable() { @Override public void run() { doStartFall(); } }); }
        @JavascriptInterface public void stopFall() { ui.post(new Runnable() { @Override public void run() { doStopFall(); } }); }
        @JavascriptInterface public void keepOn(final boolean on) {
            ui.post(new Runnable() { @Override public void run() {
                if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            } });
        }
    }
}
