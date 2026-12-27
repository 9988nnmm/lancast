package dev.yg.lancast;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * LanCast host UI (programmatic views only, no AppCompat).
 * Shows addresses, pairing code, quality options, streaming controls and accessibility status.
 */
public class MainActivity extends Activity {
    private static final String TAG = "LanCast";
    private static final int REQ_CAPTURE = 1001;
    private static final int REQ_PERMS = 1002;

    private static final int COLOR_BG = Color.parseColor("#F2F5F9");
    private static final int COLOR_CARD = Color.WHITE;
    private static final int COLOR_PRIMARY = Color.parseColor("#12508A");
    private static final int COLOR_TEXT = Color.parseColor("#1B2733");
    private static final int COLOR_MUTED = Color.parseColor("#5D6B7A");
    private static final int COLOR_OK = Color.parseColor("#1B7F3B");
    private static final int COLOR_WARN = Color.parseColor("#B25E00");
    private static final int COLOR_ERR = Color.parseColor("#B3261E");

    private final Handler handler = new Handler(Looper.getMainLooper());
    private int tick;

    private TextView addressText;
    private TextView pairingText;
    private Button resetPairingButton;
    private Spinner fpsSpinner;
    private Spinner bitrateSpinner;
    private CheckBox audioCheckBox;
    private Button startButton;
    private Button stopButton;
    private TextView statusText;
    private TextView accessibilityText;
    private Button openAccessibilityButton;
    private TextView hintText;

    private final String[] fpsLabels = {"30 fps", "60 fps"};
    private final String[] bitrateLabels = {"8 Mbps", "16 Mbps", "24 Mbps"};
    private final int[] fpsValues = {30, 60};
    private final int[] bitrateValues = {8, 16, 24};

    private boolean spinnerInit;

    private final Runnable poller = new Runnable() {
        @Override
        public void run() {
            refreshUi();
            tick++;
            if (tick % 8 == 0) {
                refreshAddresses();
            }
            handler.postDelayed(this, 500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildUi());
        loadPrefs();
        requestInitialPermissions();
        refreshAddresses();
        refreshPairing();
        refreshAccessibility();
        refreshUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshAddresses();
        refreshAccessibility();
        refreshPairing();
        handler.removeCallbacks(poller);
        handler.post(poller);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(poller);
        super.onPause();
    }

    // ------------------------------------------------------------------
    // UI construction
    // ------------------------------------------------------------------

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics()));
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(COLOR_BG);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(20), dp(18), dp(28));
        scroll.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---- header ----
        TextView title = text("LanCast 主机端", 26, COLOR_PRIMARY, true);
        root.addView(title);
        TextView subtitle = text("Android 屏幕与系统声音 → 客户端直连（TCP " + CaptureService.PORT + "）",
                13, COLOR_MUTED, false);
        subtitle.setPadding(0, dp(4), 0, dp(14));
        root.addView(subtitle);

        // ---- connection section ----
        LinearLayout addrCard = card("连接地址", root);
        addressText = text("正在检测网络…", 15, COLOR_TEXT, false);
        addressText.setTextIsSelectable(true);
        addressText.setLineSpacing(dp(3), 1f);
        addrCard.addView(addressText);
        TextView addrNote = text("服务监听 0.0.0.0:" + CaptureService.PORT
                + "；地址随 Wi-Fi / Tailscale 变化自动刷新。跨公网请使用 Tailscale（协议不加密）。",
                12, COLOR_MUTED, false);
        addrNote.setPadding(0, dp(8), 0, 0);
        addrCard.addView(addrNote);

        // ---- pairing section ----
        LinearLayout pairCard = card("配对码", root);
        pairingText = text("----", 30, COLOR_TEXT, true);
        pairingText.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        pairingText.setLetterSpacing(0.08f);
        pairingText.setTextIsSelectable(true);
        pairCard.addView(pairingText);
        TextView pairNote = text("10 位 Base32 字符（显示为 XXXX-XXXX-XX）。客户端用它计算 HMAC-SHA256 挑战响应，配对码本身不会在网络上传输。",
                12, COLOR_MUTED, false);
        pairNote.setPadding(0, dp(6), 0, dp(10));
        pairCard.addView(pairNote);
        resetPairingButton = button("重置配对码", false);
        resetPairingButton.setOnClickListener(v -> {
            if (CaptureService.getSnapshot().running) {
                toast("请先停止串流再重置配对码");
                return;
            }
            LanCastPrefs.resetPairingCode(this);
            refreshPairing();
            toast("已生成新的配对码，客户端需要重新配对");
        });
        pairCard.addView(resetPairingButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---- quality section ----
        LinearLayout qualityCard = card("画质与音频", root);
        LinearLayout fpsRow = row(qualityCard);
        TextView fpsLabel = text("帧率", 15, COLOR_TEXT, false);
        fpsLabel.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        fpsRow.addView(fpsLabel);
        fpsSpinner = new Spinner(this);
        ArrayAdapter<String> fpsAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, fpsLabels);
        fpsAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        fpsSpinner.setAdapter(fpsAdapter);
        fpsRow.addView(fpsSpinner);

        LinearLayout bitrateRow = row(qualityCard);
        TextView bitrateLabel = text("码率", 15, COLOR_TEXT, false);
        bitrateLabel.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bitrateRow.addView(bitrateLabel);
        bitrateSpinner = new Spinner(this);
        ArrayAdapter<String> bitrateAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, bitrateLabels);
        bitrateAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        bitrateSpinner.setAdapter(bitrateAdapter);
        bitrateRow.addView(bitrateSpinner);

        audioCheckBox = new CheckBox(this);
        audioCheckBox.setText("转发系统音频（AudioPlaybackCapture，48 kHz 立体声）");
        audioCheckBox.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        audioCheckBox.setTextColor(COLOR_TEXT);
        audioCheckBox.setPadding(0, dp(10), 0, dp(2));
        qualityCard.addView(audioCheckBox);

        TextView qualityNote = text("H.264 / Surface 编码 / CBR / 每 2 秒关键帧。画质与音频修改在下次开始串流时生效；开始串流后选项会锁定。",
                12, COLOR_MUTED, false);
        qualityNote.setPadding(0, dp(6), 0, 0);
        qualityCard.addView(qualityNote);

        AdapterView.OnItemSelectedListener spinnerListener = new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (spinnerInit) {
                    savePrefs();
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        };
        fpsSpinner.setOnItemSelectedListener(spinnerListener);
        bitrateSpinner.setOnItemSelectedListener(spinnerListener);
        audioCheckBox.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (spinnerInit) {
                savePrefs();
            }
        });

        // ---- streaming control section ----
        LinearLayout streamCard = card("串流控制", root);
        LinearLayout buttonRow = new LinearLayout(this);
        buttonRow.setOrientation(LinearLayout.HORIZONTAL);
        buttonRow.setGravity(Gravity.CENTER_VERTICAL);
        startButton = button("开始串流", true);
        stopButton = button("停止串流", false);
        LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        LinearLayout.LayoutParams b2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        b2.leftMargin = dp(10);
        buttonRow.addView(startButton, b1);
        buttonRow.addView(stopButton, b2);
        streamCard.addView(buttonRow);
        startButton.setOnClickListener(v -> onStartClicked());
        stopButton.setOnClickListener(v -> onStopClicked());

        statusText = text("已停止", 14, COLOR_TEXT, false);
        statusText.setLineSpacing(dp(4), 1f);
        statusText.setPadding(0, dp(14), 0, 0);
        streamCard.addView(statusText);

        // ---- accessibility section ----
        LinearLayout accCard = card("无障碍输入", root);
        accessibilityText = text("无障碍服务：检测中…", 15, COLOR_TEXT, false);
        accCard.addView(accessibilityText);
        TextView accNote = text("客户端通过它发送触控、导航键、音量与文本。未开启时仍可观看画面，但无法操控。Android 13+ 侧载应用若开关呈灰色不可点，请到 系统设置 → 应用 → LanCast → 右上角菜单 → 允许受限设置 后再开启。",
                12, COLOR_MUTED, false);
        accNote.setPadding(0, dp(6), 0, dp(10));
        accCard.addView(accNote);
        openAccessibilityButton = button("打开无障碍设置", false);
        openAccessibilityButton.setOnClickListener(v -> openAccessibilitySettings());
        accCard.addView(openAccessibilityButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---- hint section ----
        hintText = text("", 12, COLOR_MUTED, false);
        hintText.setLineSpacing(dp(3), 1f);
        hintText.setPadding(dp(2), dp(16), dp(2), 0);
        root.addView(hintText);
        hintText.setText("使用提示\n"
                + "1. 开始串流需授予“录制或投射屏幕”权限；Android 14 每次开始都会重新请求。\n"
                + "2. 音频转发需要“录音”权限（仅用于系统播放音频捕获）；授权失败时会自动退回纯视频。\n"
                + "3. Android 13+ 首次启动会请求“通知”权限，用于显示常驻串流通知。\n"
                + "4. 部分 App 禁止被捕获时，其声音会被系统静音，这是 Android 的限制。\n"
                + "5. 协议仅做挑战-响应鉴权，不加密音视频与输入数据。");

        return scroll;
    }

    private TextView text(String s, float sizeSp, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        tv.setTextColor(color);
        if (bold) {
            tv.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        }
        return tv;
    }

    private LinearLayout card(String title, LinearLayout parent) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundColor(COLOR_CARD);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        parent.addView(card, lp);
        TextView t = text(title, 13, COLOR_PRIMARY, true);
        t.setLetterSpacing(0.04f);
        t.setPadding(0, 0, 0, dp(8));
        card.addView(t);
        return card;
    }

    private LinearLayout row(LinearLayout parent) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(2), 0, dp(2));
        parent.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return row;
    }

    private Button button(String label, boolean primary) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        if (primary) {
            b.setBackgroundColor(COLOR_PRIMARY);
            b.setTextColor(Color.WHITE);
        } else {
            b.setBackgroundColor(Color.parseColor("#E3EAF2"));
            b.setTextColor(COLOR_PRIMARY);
        }
        b.setPadding(dp(14), dp(8), dp(14), dp(8));
        b.setMinimumHeight(dp(44));
        return b;
    }

    // ------------------------------------------------------------------
    // Prefs / pairing
    // ------------------------------------------------------------------

    private void loadPrefs() {
        spinnerInit = false;
        int fpsValue = LanCastPrefs.getFps(this);
        int bitrateValue = LanCastPrefs.getBitrateMbps(this);
        fpsSpinner.setSelection(fpsValue == 30 ? 0 : 1, false);
        bitrateSpinner.setSelection(bitrateValue == 8 ? 0 : (bitrateValue == 24 ? 2 : 1), false);
        audioCheckBox.setChecked(LanCastPrefs.getAudioEnabled(this));
        spinnerInit = true;
    }

    private void savePrefs() {
        LanCastPrefs.save(this, selectedFps(), selectedBitrateMbps(), audioCheckBox.isChecked());
    }

    private int selectedFps() {
        int pos = fpsSpinner.getSelectedItemPosition();
        return (pos >= 0 && pos < fpsValues.length) ? fpsValues[pos] : 60;
    }

    private int selectedBitrateMbps() {
        int pos = bitrateSpinner.getSelectedItemPosition();
        return (pos >= 0 && pos < bitrateValues.length) ? bitrateValues[pos] : 16;
    }

    private void refreshPairing() {
        String code = LanCastPrefs.getPairingCode(this);
        pairingText.setText(LanCastPrefs.formatCode(code));
    }

    // ------------------------------------------------------------------
    // Permissions / capture consent
    // ------------------------------------------------------------------

    private void requestInitialPermissions() {
        List<String> wanted = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            wanted.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            wanted.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!wanted.isEmpty()) {
            requestPermissions(wanted.toArray(new String[0]), REQ_PERMS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMS || requestCode == 1003) {
            boolean audioGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED;
            if (!audioGranted && audioCheckBox.isChecked()) {
                toast("未授予录音权限：开始串流时将自动关闭音频转发");
            }
        }
    }

    private void onStartClicked() {
        CaptureService.Snapshot snap = CaptureService.getSnapshot();
        if (snap.running) {
            return;
        }
        boolean wantAudio = audioCheckBox.isChecked();
        if (wantAudio && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1003);
            toast("音频转发需要录音权限；请允许后重试，或关闭音频转发仅串流视频");
            return;
        }
        savePrefs();
        try {
            MediaProjectionManager mpm =
                    (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            if (mpm == null) {
                toast("MediaProjectionManager 不可用");
                return;
            }
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
        } catch (Exception e) {
            Log.e(TAG, "cannot request screen capture", e);
            toast("请求屏幕捕获授权失败：" + e.getMessage());
        }
    }

    private void onStopClicked() {
        try {
            Intent stop = new Intent(this, CaptureService.class);
            stop.setAction(CaptureService.ACTION_STOP);
            startService(stop);
        } catch (Exception e) {
            Log.e(TAG, "stopService failed", e);
            stopService(new Intent(this, CaptureService.class));
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_CAPTURE) {
            return;
        }
        if (resultCode != RESULT_OK || data == null) {
            toast("已取消屏幕捕获授权");
            return;
        }
        try {
            Intent svc = new Intent(this, CaptureService.class);
            svc.setAction(CaptureService.ACTION_START);
            svc.putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode);
            svc.putExtra(CaptureService.EXTRA_RESULT_DATA, data);
            svc.putExtra(CaptureService.EXTRA_FPS, selectedFps());
            svc.putExtra(CaptureService.EXTRA_BITRATE_MBPS, selectedBitrateMbps());
            svc.putExtra(CaptureService.EXTRA_AUDIO, audioCheckBox.isChecked());
            svc.putExtra(CaptureService.EXTRA_PAIRING_CODE, LanCastPrefs.getPairingCode(this));
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(svc);
            } else {
                startService(svc);
            }
        } catch (Exception e) {
            Log.e(TAG, "cannot start CaptureService", e);
            toast("启动串流服务失败：" + e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // Status rendering
    // ------------------------------------------------------------------

    private void refreshUi() {
        CaptureService.Snapshot s = CaptureService.getSnapshot();
        boolean running = s.running;

        startButton.setEnabled(!running);
        stopButton.setEnabled(running);
        resetPairingButton.setEnabled(!running);
        fpsSpinner.setEnabled(!running);
        bitrateSpinner.setEnabled(!running);
        audioCheckBox.setEnabled(!running);
        startButton.setAlpha(running ? 0.45f : 1f);
        stopButton.setAlpha(running ? 1f : 0.45f);

        if (!running) {
            SpannableStringBuilder sb = new SpannableStringBuilder("● 已停止");
            sb.setSpan(new ForegroundColorSpan(COLOR_MUTED), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (s.error != null && !s.error.isEmpty()) {
                sb.append("\n上次错误：").append(s.error);
            }
            statusText.setText(sb);
            return;
        }

        SpannableStringBuilder sb = new SpannableStringBuilder();
        String head;
        int headColor;
        if (s.clientConnected) {
            head = "● 串流中 · 已连接 " + (s.clientAddress != null ? s.clientAddress : "");
            headColor = COLOR_OK;
        } else {
            head = "● 串流中 · 等待客户端连接";
            headColor = COLOR_WARN;
        }
        sb.append(head);
        sb.setSpan(new ForegroundColorSpan(headColor), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new StyleSpan(Typeface.BOLD), 0, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);

        sb.append("\n编码：").append(String.valueOf(s.width)).append("×").append(String.valueOf(s.height))
                .append(" @ ").append(String.valueOf(s.fps)).append(" fps · ")
                .append(String.valueOf(s.bitrateMbps)).append(" Mbps · H.264");
        if (s.encoderName != null && !s.encoderName.isEmpty()) {
            sb.append("（").append(s.encoderName).append("）");
        }
        if (s.audioActive) {
            sb.append("\n音频：转发中（48 kHz · 立体声 · PCM s16le）");
        } else {
            sb.append("\n音频：未开启");
            if (s.audioError != null && !s.audioError.isEmpty()) {
                sb.append("（").append(s.audioError).append("）");
            }
        }
        sb.append("\n丢帧：视频 ").append(String.valueOf(s.videoDropped))
                .append(" · 音频 ").append(String.valueOf(s.audioDropped));
        if (s.error != null && !s.error.isEmpty()) {
            sb.append("\n错误：").append(s.error);
        }
        statusText.setText(sb);
    }

    // ------------------------------------------------------------------
    // Addresses
    // ------------------------------------------------------------------

    private void refreshAddresses() {
        String text;
        try {
            Set<String> lan = new LinkedHashSet<>();
            Set<String> ts = new LinkedHashSet<>();
            Set<String> other = new LinkedHashSet<>();
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp() || nif.isLoopback()) {
                    continue;
                }
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (!(addr instanceof Inet4Address)) {
                        continue;
                    }
                    if (addr.isLoopbackAddress() || addr.isLinkLocalAddress()) {
                        continue;
                    }
                    String ip = addr.getHostAddress();
                    if (ip == null) {
                        continue;
                    }
                    if (isTailscale(addr)) {
                        ts.add(ip);
                    } else if (addr.isSiteLocalAddress()) {
                        lan.add(ip);
                    } else {
                        other.add(ip);
                    }
                }
            }
            StringBuilder sb = new StringBuilder();
            appendGroup(sb, "局域网", lan);
            appendGroup(sb, "Tailscale", ts);
            appendGroup(sb, "其他", other);
            if (sb.length() == 0) {
                text = "未检测到可用的局域网或 Tailscale IPv4 地址\n请连接 Wi-Fi 或 Tailscale 后重试。";
            } else {
                text = sb.toString().trim();
            }
        } catch (Exception e) {
            text = "获取网络地址失败：" + e.getMessage();
        }
        addressText.setText(text);
    }

    private static void appendGroup(StringBuilder sb, String label, Set<String> ips) {
        for (String ip : ips) {
            sb.append(label).append("  ").append(ip).append(":").append(CaptureService.PORT).append("\n");
        }
    }

    /** 100.64.0.0/10 (RFC 6598, used by Tailscale). */
    private static boolean isTailscale(InetAddress addr) {
        byte[] b = addr.getAddress();
        if (b.length != 4) {
            return false;
        }
        int first = b[0] & 0xff;
        int second = b[1] & 0xff;
        return first == 100 && second >= 64 && second <= 127;
    }

    // ------------------------------------------------------------------
    // Accessibility
    // ------------------------------------------------------------------

    private void refreshAccessibility() {
        boolean enabled = isAccessibilityServiceEnabled();
        accessibilityText.setText(enabled ? "无障碍服务：已开启" : "无障碍服务：未开启（客户端无法触控/按键/输入）");
        accessibilityText.setTextColor(enabled ? COLOR_OK : COLOR_WARN);
    }

    private boolean isAccessibilityServiceEnabled() {
        try {
            String enabled = Settings.Secure.getString(getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabled == null) {
                return false;
            }
            String target = getPackageName() + "/" + InputAccessibilityService.class.getName();
            String targetShort = getPackageName() + "/." + InputAccessibilityService.class.getSimpleName();
            for (String item : enabled.split(":")) {
                if (item.equalsIgnoreCase(target) || item.equalsIgnoreCase(targetShort)) {
                    return true;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "cannot read accessibility state", e);
        }
        return false;
    }

    private void openAccessibilitySettings() {
        try {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        } catch (Exception e) {
            toast("无法打开无障碍设置：" + e.getMessage());
        }
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
    }
}
