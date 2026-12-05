package io.bandface.installer;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@SuppressLint("MissingPermission")
public final class MainActivity extends Activity {
    private static final int BG = 0xff101516;
    private static final int SURFACE = 0xff192120;
    private static final int BORDER = 0xff303d37;
    private static final int TEXT = 0xfff1f5ed;
    private static final int MUTED = 0xffa8b5aa;
    private static final int ACCENT = 0xffc8f678;
    private static final int ERROR = 0xffffb4a4;
    private static final int PICK_FILE = 1;
    private static final int BLUETOOTH_PERMISSIONS = 2;
    private static final int ENABLE_BLUETOOTH = 3;
    private static final int PICK_PAIRING_LOG = 4;
    private static final int PICK_FIRMWARE = 5;
    private record Band(BluetoothDevice device, BandModel model) {}
    private record ConnectionSettings(BandModel.Transport transport, String deviceId) {}

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final java.util.Set<String> displayedBands = new java.util.HashSet<>();
    private final Runnable scanTimeout = () -> endScan(true);
    private LinearLayout discovered;
    private LinearLayout fileDetails;
    private Button scanButton;
    private Button manageButton;
    private Button connectionButton;
    private Button firmwareButton;
    private Button chooseButton;
    private Button importLogButton;
    private Button installButton;
    private Button cancelButton;
    private TextView deviceState;
    private TextView fileState;
    private TextView logState;
    private TextView transferState;
    private EditText keyInput;
    private ProgressBar progress;
    private BluetoothLeScanner scanner;
    private ScanCallback scanCallback;
    private Band selectedBand;
    private String pairingDeviceId = "";
    private boolean useBleV2;
    private WatchfaceFile selectedFace;
    private WatchfaceManagerDialog watchfaceManager;
    private FirmwareUpdateDialog firmwareUpdate;
    private Thread transferThread;
    private volatile boolean cancelRequested;
    private boolean importing;
    private boolean importingLog;
    private boolean autofilledKey;
    private String autofilledAddress;
    private boolean transferring;
    private boolean destroyed;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildScreen();
        refreshButtons();
    }

    private void buildScreen() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setBackgroundColor(BG);
        setContentView(scroll);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                var safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()
                        | WindowInsets.Type.ime());
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            }
            return insets;
        });

        LinearLayout page = column();
        page.setPadding(dp(22), dp(20), dp(22), dp(28));
        page.setFocusableInTouchMode(true);
        scroll.addView(page, new ScrollView.LayoutParams(-1, -2));

        LinearLayout masthead = row();
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_bandface);
        icon.setBackground(shape(SURFACE, 12, BORDER));
        icon.setClipToOutline(true);
        masthead.addView(icon, new LinearLayout.LayoutParams(dp(37), dp(37)));
        TextView brand = text("腕上表盘", 18, TEXT, true);
        LinearLayout.LayoutParams brandParams = new LinearLayout.LayoutParams(0, -2, 1);
        brandParams.leftMargin = dp(11);
        masthead.addView(brand, brandParams);
        add(page, masthead, 0);

        LinearLayout hero = column();
        hero.setPadding(dp(18), dp(17), dp(18), dp(17));
        hero.setBackground(shape(0xff263326, 19, 0xff3b5236));
        add(hero, text("小米手环 8–11", 26, ACCENT, true), 0);
        add(hero, text("通过蓝牙安装、切换和管理表盘。", 13, TEXT, false), 5);
        add(page, hero, 16);

        LinearLayout device = section(page, "手环");
        deviceState = text("搜索附近或已配对的小米手环。", 13, MUTED, false);
        add(device, deviceState, 4);
        discovered = column();
        add(device, discovered, 0);
        scanButton = button("搜索手环", false, view -> search());
        add(device, scanButton, 8);
        manageButton = button("管理表盘", false, view -> manageWatchfaces());
        add(device, manageButton, 6);
        connectionButton = button("连接设置", false, view -> configureConnection());
        add(device, connectionButton, 6);

        keyInput = new EditText(this);
        keyInput.setTextSize(14);
        keyInput.setSingleLine(true);
        keyInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        keyInput.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING | EditorInfo.IME_ACTION_DONE);
        keyInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(40)});
        keyInput.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        keyInput.setSaveEnabled(false);
        keyInput.setHint("手环认证密钥");
        keyInput.setContentDescription("手环认证密钥，32 位十六进制");
        keyInput.setHintTextColor(MUTED);
        keyInput.setTextColor(TEXT);
        keyInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        keyInput.setBackground(shape(BG, 10, BORDER));
        keyInput.setMinHeight(dp(46));
        add(device, keyInput, 8);
        add(device, text("手动输入 32 位密钥，或导入小米运动健康日志。", 12, MUTED, false), 5);
        importLogButton = button("导入日志 ZIP", false, view -> pickDocument(PICK_PAIRING_LOG));
        add(device, importLogButton, 8);
        logState = text("", 12, MUTED, false);
        logState.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        logState.setVisibility(View.GONE);
        add(device, logState, 5);
        keyInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable value) {
                if (autofilledKey) logState.setVisibility(View.GONE);
                autofilledKey = false;
                autofilledAddress = null;
                refreshButtons();
            }
        });

        LinearLayout file = section(page, "表盘文件");
        fileState = text("选择为目标机型制作的 .bin 或 .face 表盘。", 13, MUTED, false);
        add(file, fileState, 4);
        fileDetails = row();
        fileDetails.setVisibility(View.GONE);
        add(file, fileDetails, 7);
        chooseButton = button("选择文件", false, view -> pickDocument(PICK_FILE));
        add(file, chooseButton, 8);

        LinearLayout actions = section(page, "安装状态");
        transferState = text("等待选择手环和表盘。", 13, MUTED, false);
        transferState.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(actions, transferState, 4);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setProgressTintList(ColorStateList.valueOf(ACCENT));
        progress.setMax(100);
        progress.setVisibility(View.GONE);
        add(actions, progress, 6);
        installButton = button("安装并启用", true, view -> confirmInstall());
        add(actions, installButton, 8);
        cancelButton = button("取消连接或传输", false, view -> cancelTransfer());
        cancelButton.setVisibility(View.GONE);
        add(actions, cancelButton, 6);

        LinearLayout firmware = section(page, "固件");
        firmwareButton = button("手环固件升级", false, view -> openFirmwareUpdate());
        add(firmware, firmwareButton, 6);
        page.requestFocus();
    }

    private void search() {
        if (scanner != null) {
            endScan(true);
            return;
        }
        if (!hasBluetoothPermissions()) {
            requestPermissions(permissions(), BLUETOOTH_PERMISSIONS);
            return;
        }
        BluetoothManager manager = getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null) {
            deviceState.setText("此手机不支持蓝牙。");
            return;
        }
        if (!adapter.isEnabled()) {
            startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), ENABLE_BLUETOOTH);
            return;
        }
        displayedBands.clear();
        discovered.removeAllViews();
        for (BluetoothDevice device : adapter.getBondedDevices()) showBand(device, device.getName());
        for (BluetoothDevice device : manager.getConnectedDevices(BluetoothProfile.GATT)) {
            showBand(device, device.getName());
        }
        BluetoothLeScanner activeScanner = adapter.getBluetoothLeScanner();
        if (activeScanner == null) {
            deviceState.setText("蓝牙暂不可用，请稍后重试。");
            return;
        }
        ScanCallback callback = new ScanCallback() {
            @Override
            public void onScanResult(int callbackType, ScanResult result) {
                main.post(() -> {
                    if (scanCallback != this) return;
                    String name = result.getScanRecord() == null ? null : result.getScanRecord().getDeviceName();
                    showBand(result.getDevice(), name != null ? name : result.getDevice().getName());
                });
            }

            @Override
            public void onScanFailed(int errorCode) {
                main.post(() -> {
                    if (scanCallback != this) return;
                    endScan(false);
                    deviceState.setText("蓝牙搜索失败（" + errorCode + "），请重试。");
                });
            }
        };
        scanner = activeScanner;
        scanCallback = callback;
        try {
            scanner.startScan(callback);
            deviceState.setText("正在搜索附近手环…");
            scanButton.setText("停止搜索");
            main.postDelayed(scanTimeout, 12000);
        } catch (RuntimeException e) {
            endScan(false);
            deviceState.setText("无法开始蓝牙搜索。请检查蓝牙权限。");
        }
    }

    private void showBand(BluetoothDevice band, String name) {
        BandModel model = BandModel.fromBluetoothName(name);
        if (model == null) return;
        String address = band.getAddress();
        if (!displayedBands.add(address)) return;
        String suffix = address.substring(address.length() - 5);
        Button button = button(name + " · " + suffix, false, view -> {
            if (autofilledKey && autofilledAddress == null) autofilledAddress = address;
            boolean changedDevice = selectedBand != null && !address.equals(selectedBand.device().getAddress());
            if ((autofilledKey && !PairingLogZip.matchesAddress(address, autofilledAddress))
                    || (!autofilledKey && changedDevice && keyInput.length() > 0)) {
                keyInput.getText().clear();
                showLogState("已切换手环，请导入对应日志或手动输入密钥。", MUTED);
            }
            if (changedDevice || (selectedBand != null && selectedBand.model() != model)) {
                pairingDeviceId = "";
                useBleV2 = false;
            }
            selectedBand = new Band(band, model);
            endScan(false);
            deviceState.setText("已选择 " + name + " · " + suffix);
            discovered.removeAllViews();
            resetTransferFeedback();
            updateFileCompatibility();
            refreshButtons();
        });
        add(discovered, button, 5);
    }

    private void endScan(boolean updateStatus) {
        main.removeCallbacks(scanTimeout);
        BluetoothLeScanner activeScanner = scanner;
        ScanCallback callback = scanCallback;
        scanner = null;
        scanCallback = null;
        if (activeScanner != null && hasBluetoothPermissions()) {
            try {
                activeScanner.stopScan(callback);
            } catch (RuntimeException ignored) {
                // The adapter may have already stopped when Bluetooth was disabled.
            }
        }
        scanButton.setText("搜索手环");
        if (updateStatus) {
            if (!displayedBands.isEmpty()) deviceState.setText("选择要使用的手环。");
            else if (selectedBand == null) {
                deviceState.setText("未发现支持的手环。请在小米运动健康中完成配对后再搜索。");
            } else deviceState.setText("未发现其他手环。已保留所选设备。");
        }
    }

    private void pickDocument(int request) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*");
        if (request == PICK_PAIRING_LOG) {
            intent.putExtra(Intent.EXTRA_MIME_TYPES,
                    new String[]{"application/zip", "application/x-zip-compressed", "application/octet-stream"});
        }
        startActivityForResult(intent, request);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK) return;
        if (request == ENABLE_BLUETOOTH) search();
        if (data == null || data.getData() == null) return;
        if (request == PICK_FILE) loadFile(data.getData());
        if (request == PICK_PAIRING_LOG) loadPairingLog(data.getData());
        if (request == PICK_FIRMWARE && firmwareUpdate != null) firmwareUpdate.load(data.getData());
    }

    private void loadPairingLog(Uri uri) {
        String address = selectedBand == null ? null : selectedBand.device().getAddress();
        importingLog = true;
        showLogState("正在读取日志 ZIP…", MUTED);
        refreshButtons();
        worker.execute(() -> {
            try (InputStream stream = getContentResolver().openInputStream(uri)) {
                if (stream == null) throw new IOException();
                PairingLogZip.Result result = PairingLogZip.read(stream, address);
                main.post(() -> showPairingLog(result, address));
            } catch (IOException | RuntimeException e) {
                String message = e instanceof PairingLogZip.InvalidArchive ? e.getMessage()
                        : "无法读取日志 ZIP，请重新选择导出的文件。";
                main.post(() -> {
                    if (destroyed) return;
                    importingLog = false;
                    showLogState(message, ERROR);
                    refreshButtons();
                });
            }
        });
    }

    private void showPairingLog(PairingLogZip.Result result, String address) {
        if (destroyed) return;
        importingLog = false;
        String currentAddress = selectedBand == null ? null : selectedBand.device().getAddress();
        if (!Objects.equals(address, currentAddress)) {
            showLogState("手环已更换，请重新导入对应日志。", ERROR);
        } else {
            switch (result.kind()) {
                case FOUND -> {
                    keyInput.setText(result.key());
                    keyInput.setError(null);
                    autofilledKey = true;
                    autofilledAddress = result.address();
                    showLogState("已从日志填入手环认证密钥。", ACCENT);
                }
                case NO_KEY -> showLogState("日志中未找到手环认证密钥。", ERROR);
                case AMBIGUOUS -> showLogState("日志里有多个候选密钥。请选择手环并导入对应日志，或手动输入。", ERROR);
                case OTHER_DEVICE -> showLogState("日志里的密钥属于另一只设备，请选择对应日志。", ERROR);
            }
        }
        refreshButtons();
    }

    private void showLogState(String message, int color) {
        logState.setText(message);
        logState.setTextColor(color);
        logState.setVisibility(View.VISIBLE);
    }

    private void loadFile(Uri uri) {
        importing = true;
        selectedFace = null;
        resetTransferFeedback();
        fileDetails.setVisibility(View.GONE);
        fileDetails.removeAllViews();
        fileState.setText("正在检查表盘文件…");
        fileState.setTextColor(MUTED);
        refreshButtons();
        worker.execute(() -> {
            try {
                String filename = "本地表盘";
                try (Cursor cursor = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME},
                        null, null, null)) {
                    if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) filename = cursor.getString(0);
                }
                try (InputStream stream = getContentResolver().openInputStream(uri)) {
                    if (stream == null) throw new IOException("无法读取此文件。");
                    WatchfaceFile file = WatchfaceFile.load(stream, filename);
                    main.post(() -> showFile(file));
                }
            } catch (IOException | RuntimeException e) {
                main.post(() -> {
                    if (destroyed) return;
                    importing = false;
                    fileState.setText(e instanceof IOException && e.getMessage() != null
                            ? e.getMessage() : "无法打开表盘文件，请重试。");
                    fileState.setTextColor(ERROR);
                    refreshButtons();
                });
            }
        });
    }

    private void showFile(WatchfaceFile face) {
        if (destroyed) return;
        importing = false;
        selectedFace = face;
        updateFileCompatibility();
        if (face.preview() != null) {
            ImageView image = new ImageView(this);
            image.setImageBitmap(face.preview());
            image.setContentDescription("表盘预览");
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            fileDetails.addView(image, new LinearLayout.LayoutParams(dp(55), dp(100)));
        }
        LinearLayout metadata = column();
        TextView name = text(face.title(), 16, TEXT, true);
        name.setMaxLines(2);
        name.setEllipsize(TextUtils.TruncateAt.END);
        add(metadata, name, 0);
        String details = String.format(Locale.ROOT, "ID %s\n%d × %d · %.1f KiB",
                face.id(), face.width(), face.height(), face.bytes().length / 1024.0);
        add(metadata, text(details, 12, MUTED, false), 3);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, 1);
        if (face.preview() != null) params.leftMargin = dp(10);
        fileDetails.addView(metadata, params);
        fileDetails.setVisibility(View.VISIBLE);
        refreshButtons();
    }

    private void updateFileCompatibility() {
        if (selectedFace == null) return;
        if (selectedBand == null) {
            fileState.setText("已读取文件。选择手环后核对尺寸。");
            fileState.setTextColor(MUTED);
        } else if (selectedFace.matches(selectedBand.model())) {
            fileState.setText("预览尺寸符合 " + selectedBand.model().label());
            fileState.setTextColor(ACCENT);
        } else {
            fileState.setText("预览尺寸与 " + selectedBand.model().label() + "（"
                    + selectedBand.model().screenSize() + "）不符。");
            fileState.setTextColor(ERROR);
        }
    }

    private boolean compatibleFileSelected() {
        return selectedBand != null && selectedFace != null && selectedFace.matches(selectedBand.model());
    }

    private void confirmInstall() {
        if (transferring || importingLog || !compatibleFileSelected()) return;
        if (!verifyBandAccess()) return;
        new AlertDialog.Builder(this)
                .setTitle("安装这个表盘？")
                .setMessage(selectedFace.title() + "\n目标机型 · " + selectedBand.model().label()
                        + "\n\n请确认表盘是为该机型制作的。同尺寸的不同机型也可能使用不同的表盘资源。"
                        + "\n传输时请让手环靠近手机，并保持本页打开。")
                .setNegativeButton("返回", null)
                .setPositiveButton("安装", (dialog, which) -> startTransfer(false))
                .show();
    }

    private void manageWatchfaces() {
        if (transferring || importing || importingLog || selectedBand == null || !verifyBandAccess()) return;
        Band band = selectedBand;
        ConnectionSettings settings = connectionSettings(band);
        endScan(false);
        discovered.removeAllViews();
        watchfaceManager = new WatchfaceManagerDialog(this, worker, readKey(),
                (key, feedback) -> bandConnections(band, settings, key, feedback));
        watchfaceManager.show();
    }

    private void openFirmwareUpdate() {
        if (transferring || importing || importingLog) return;
        Band band = selectedBand;
        endScan(false);
        discovered.removeAllViews();
        if (band == null || band.model() != BandModel.BAND_8 || !hasBluetoothPermissions()
                || !keyText().matches("[a-fA-F0-9]{32}")) {
            firmwareUpdate = new FirmwareUpdateDialog(this, worker, null, null, () -> pickDocument(PICK_FIRMWARE));
            return;
        }
        ConnectionSettings settings = connectionSettings(band);
        firmwareUpdate = new FirmwareUpdateDialog(this, worker, readKey(),
                (key, feedback) -> bandConnections(band, settings, key, feedback),
                () -> pickDocument(PICK_FIRMWARE));
    }

    private ConnectionSettings connectionSettings(Band band) {
        return new ConnectionSettings(band.model().transport(useBleV2), pairingDeviceId);
    }

    private void configureConnection() {
        if (selectedBand == null) return;
        BandModel model = selectedBand.model();
        LinearLayout body = column();
        body.setPadding(dp(24), dp(8), dp(24), dp(4));
        CheckBox ble = new CheckBox(this);
        if (model.offersBleV2()) {
            ble.setText("使用 BLE v2（实验）");
            ble.setChecked(useBleV2);
            add(body, ble, 0);
            add(body, text("适用于提供 BLE v2 通道的手环 9 固件。", 13, MUTED, false), 2);
        }
        EditText identity = new EditText(this);
        identity.setHint("配对设备 ID");
        identity.setSingleLine(true);
        identity.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        identity.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        identity.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        identity.setSaveEnabled(false);
        identity.setFilters(new InputFilter[]{new InputFilter.LengthFilter(256)});
        identity.setText(pairingDeviceId);
        add(body, identity, 8);
        add(body, text("按配对记录中的 deviceId 原样填写。默认连接方式可留空。", 13, MUTED, false), 2);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("连接设置 · " + model.label())
                .setView(body)
                .setNegativeButton("取消", null)
                .setPositiveButton("确定", null)
                .show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String deviceId = identity.getText().toString().trim();
            if (ble.isChecked() && deviceId.isEmpty()) {
                identity.setError("请输入 BLE v2 所需的配对设备 ID。");
                identity.requestFocus();
                return;
            }
            pairingDeviceId = deviceId;
            useBleV2 = model.offersBleV2() && ble.isChecked();
            dialog.dismiss();
        });
    }

    private boolean verifyBandAccess() {
        if (!hasBluetoothPermissions()) {
            requestPermissions(permissions(), BLUETOOTH_PERMISSIONS);
            return false;
        }
        if (connectionSettings(selectedBand).transport() == BandModel.Transport.CLASSIC
                && selectedBand.device().getBondState() != BluetoothDevice.BOND_BONDED) {
            AlertDialog.Builder pairing = new AlertDialog.Builder(this)
                    .setTitle("需要经典蓝牙配对")
                    .setMessage("请在小米运动健康中完成配对，确认系统蓝牙显示手环已配对，再返回搜索。")
                    .setNegativeButton("关闭", null);
            if (selectedBand.model().offersBleV2()) {
                pairing.setPositiveButton("连接设置", (dialog, which) -> configureConnection());
            }
            pairing.show();
            return false;
        }
        if (!keyText().matches("[a-fA-F0-9]{32}")) {
            keyInput.setError("请输入 32 位十六进制认证密钥。");
            keyInput.requestFocus();
            return false;
        }
        ((InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE))
                .hideSoftInputFromWindow(keyInput.getWindowToken(), 0);
        return true;
    }

    private String keyText() {
        String hex = keyInput.getText().toString().trim();
        if (hex.regionMatches(true, 0, "0x", 0, 2)) hex = hex.substring(2);
        return hex;
    }

    private byte[] readKey() {
        String hex = keyText();
        byte[] key = new byte[16];
        for (int i = 0; i < key.length; i++) {
            key[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return key;
    }

    private void startTransfer(boolean reinstall) {
        if (!compatibleFileSelected()) {
            finishTransfer("请选择为当前手环制作的表盘文件。", ERROR);
            return;
        }
        if (!keyText().matches("[a-fA-F0-9]{32}")) {
            finishTransfer("请输入 32 位十六进制认证密钥。", ERROR);
            return;
        }
        byte[] key = readKey();
        Band band = selectedBand;
        ConnectionSettings settings = connectionSettings(band);
        WatchfaceFile face = selectedFace;
        endScan(false);
        discovered.removeAllViews();
        transferring = true;
        cancelRequested = false;
        progress.setProgress(0);
        progress.setVisibility(View.VISIBLE);
        cancelButton.setVisibility(View.VISIBLE);
        cancelButton.setEnabled(true);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        status(reinstall ? "正在连接手环并核对旧副本…" : "正在建立蓝牙连接…", MUTED);
        refreshButtons();
        worker.execute(() -> {
            synchronized (this) {
                transferThread = Thread.currentThread();
            }
            String outcome = "已在手环上启用 " + face.title() + "。";
            int color = ACCENT;
            boolean confirmationRequired = false;
            try {
                if (cancelRequested) throw new InterruptedException();
                XiaomiWatchfaces.Connections connections = bandConnections(band, settings, key, this::postProgress);
                if (reinstall) {
                    XiaomiWatchfaces.reinstall(connections, face, this::postProgress);
                } else {
                    connections.withLink(link -> {
                        XiaomiWatchfaces.install(link, face, this::postProgress);
                        return null;
                    });
                }
            } catch (XiaomiWatchfaces.AlreadyInstalled e) {
                confirmationRequired = true;
            } catch (InterruptedException e) {
                outcome = reinstall ? "重装已取消。请在手环上核对当前表盘。"
                        : "传输已取消。若已传完，请在手环上核对表盘。";
                color = MUTED;
            } catch (Exception e) {
                outcome = e instanceof SecurityException ? "蓝牙权限不可用，请在系统设置中重新授权。"
                        : e.getMessage();
                if (outcome == null || outcome.isBlank()) outcome = "安装失败，蓝牙会话已结束。";
                color = ERROR;
            } finally {
                Arrays.fill(key, (byte) 0);
                synchronized (this) {
                    transferThread = null;
                    Thread.interrupted();
                }
            }
            if (confirmationRequired) {
                main.post(() -> confirmReinstall(face.title()));
            } else {
                String result = outcome;
                int resultColor = color;
                main.post(() -> finishTransfer(result, resultColor));
            }
        });
    }

    private XiaomiWatchfaces.Connections bandConnections(Band band, ConnectionSettings settings, byte[] key,
                                                          XiaomiWatchfaces.Progress feedback) {
        return new XiaomiWatchfaces.Connections() {
            @Override
            public <T> T withLink(XiaomiWatchfaces.Operation<T> operation) throws Exception {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                if (settings.transport() == BandModel.Transport.CLASSIC) {
                    feedback.update("正在连接经典蓝牙串口", 0);
                    try (ClassicPipe pipe = new ClassicPipe()) {
                        pipe.open(band.device());
                        return runStreamOperation(pipe, true, key, settings.deviceId(), feedback, operation);
                    }
                }
                try (GattPipe pipe = new GattPipe()) {
                    boolean requireV2 = settings.transport() == BandModel.Transport.BLE_V2;
                    if (pipe.open(getApplicationContext(), band.device(), requireV2)) {
                        return runStreamOperation(pipe.v2Stream(), false, key, settings.deviceId(), feedback, operation);
                    }
                    try (XiaomiBleV1 link = new XiaomiBleV1(pipe)) {
                        feedback.update("正在验证手环身份", 0);
                        link.authenticate(key, settings.deviceId());
                        return runConnected(operation, link);
                    }
                }
            }
        };
    }

    private static <T> T runStreamOperation(XiaomiStreamLink.Stream stream, boolean classic, byte[] key, String deviceId,
                                            XiaomiWatchfaces.Progress feedback, XiaomiWatchfaces.Operation<T> operation)
            throws Exception {
        try (XiaomiStreamLink link = new XiaomiStreamLink(stream, classic)) {
            feedback.update("正在验证手环身份", 0);
            link.authenticate(key, deviceId);
            return runConnected(operation, link);
        }
    }

    private static <T> T runConnected(XiaomiWatchfaces.Operation<T> operation, XiaomiWatchfaces.Link link)
            throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        return operation.run(link);
    }

    private void confirmReinstall(String title) {
        if (destroyed) return;
        if (cancelRequested) {
            declineReinstall();
            return;
        }
        progress.setVisibility(View.GONE);
        cancelButton.setVisibility(View.GONE);
        status("手环上已有同 ID 的表盘，等待确认重装。", MUTED);
        new AlertDialog.Builder(this)
                .setTitle("重装这个表盘？")
                .setMessage(title + "\n\n重装会移除手环上的旧副本，旧表盘的自定义设置可能重置。"
                        + "如果它正在使用，应用会临时切到另一款表盘。"
                        + "\n\n确认移除后，应用会重连、从头上传并核对启用状态。")
                .setNegativeButton("取消", (dialog, which) -> declineReinstall())
                .setPositiveButton("移除并重装", (dialog, which) -> startTransfer(true))
                .setOnCancelListener(dialog -> declineReinstall())
                .show();
    }

    private void declineReinstall() {
        cancelRequested = true;
        finishTransfer("重装已取消。", MUTED);
    }

    private void postProgress(String message, int percent) {
        main.post(() -> {
            if (destroyed || cancelRequested) return;
            progress.setProgress(percent);
            status(percent == 0 ? message : message + " · " + percent + "%", MUTED);
        });
    }

    private void finishTransfer(String result, int color) {
        if (destroyed) return;
        transferring = false;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        cancelButton.setVisibility(View.GONE);
        if (color != ACCENT) progress.setVisibility(View.GONE);
        status(result, color);
        refreshButtons();
    }

    private void cancelTransfer() {
        cancelRequested = true;
        synchronized (this) {
            if (transferThread != null) transferThread.interrupt();
        }
        cancelButton.setEnabled(false);
        status("正在结束蓝牙连接…", MUTED);
    }

    private void status(String text, int color) {
        transferState.setText(text);
        transferState.setTextColor(color);
    }

    private void resetTransferFeedback() {
        cancelRequested = false;
        progress.setVisibility(View.GONE);
        status("等待选择手环和表盘。", MUTED);
    }

    private void refreshButtons() {
        boolean pickingEnabled = !transferring && !importing && !importingLog;
        scanButton.setEnabled(!transferring && !importingLog);
        manageButton.setEnabled(pickingEnabled && selectedBand != null);
        connectionButton.setVisibility(selectedBand == null ? View.GONE : View.VISIBLE);
        connectionButton.setEnabled(pickingEnabled && selectedBand != null);
        manageButton.setAlpha(manageButton.isEnabled() ? 1f : 0.55f);
        chooseButton.setEnabled(pickingEnabled);
        firmwareButton.setEnabled(pickingEnabled);
        importLogButton.setEnabled(pickingEnabled);
        keyInput.setEnabled(!transferring && !importingLog);
        installButton.setEnabled(pickingEnabled && compatibleFileSelected());
        installButton.setAlpha(installButton.isEnabled() ? 1f : 0.55f);
        if (!transferring && progress.getVisibility() == View.GONE
                && transferState.getCurrentTextColor() == MUTED && !cancelRequested) {
            String ready = keyText().matches("[a-fA-F0-9]{32}") ? "表盘和手环已就绪。"
                    : "输入密钥后即可安装。";
            status(compatibleFileSelected() ? ready : "等待选择手环和兼容的表盘。", MUTED);
        }
    }

    private boolean hasBluetoothPermissions() {
        for (String permission : permissions()) {
            if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    private static String[] permissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            return new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT};
        }
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request != BLUETOOTH_PERMISSIONS) return;
        if (hasBluetoothPermissions()) search();
        else deviceState.setText("请允许附近设备权限，以搜索和连接手环。");
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (scanner != null) endScan(false);
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        if (watchfaceManager != null) watchfaceManager.close();
        if (firmwareUpdate != null) firmwareUpdate.close();
        if (transferring) cancelTransfer();
        worker.shutdownNow();
        super.onDestroy();
    }

    private LinearLayout section(LinearLayout page, String title) {
        LinearLayout box = column();
        box.setPadding(dp(13), dp(11), dp(13), dp(11));
        box.setBackground(shape(SURFACE, 16, BORDER));
        add(box, text(title, 16, TEXT, true), 0);
        add(page, box, 10);
        return box;
    }

    private TextView text(String contents, float size, int color, boolean bold) {
        TextView label = new TextView(this);
        label.setText(contents);
        label.setTextSize(size);
        label.setTextColor(color);
        if (bold) label.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return label;
    }

    private Button button(String contents, boolean primary, View.OnClickListener onClick) {
        Button button = new Button(this);
        button.setText(contents);
        button.setAllCaps(false);
        button.setTextSize(14);
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        button.setTextColor(primary ? BG : TEXT);
        button.setMinHeight(dp(48));
        button.setMinimumHeight(dp(48));
        button.setPadding(dp(8), 0, dp(8), 0);
        button.setStateListAnimator(null);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x3079856b),
                shape(primary ? ACCENT : 0xff27332c, 12, 0), null));
        button.setOnClickListener(onClick);
        return button;
    }

    private GradientDrawable shape(int fill, int radius, int stroke) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(dp(radius));
        if (stroke != Color.TRANSPARENT) shape.setStroke(dp(1), stroke);
        return shape;
    }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    private LinearLayout row() {
        LinearLayout view = new LinearLayout(this);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    private void add(LinearLayout parent, View view, int top) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(top);
        parent.addView(view, params);
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
