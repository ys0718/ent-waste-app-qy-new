package com.grkj.ytjqy_pad.mvp.view.activity.bluetooth;

import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.Switch;
import android.widget.TextView;

import androidx.annotation.NonNull;

import com.grkj.module_hardware.weight.SppBluetoothScale;
import com.grkj.ytjqy_pad.R;
import com.grkj.ytjqy_pad.base.SimpleActivity;
import com.grkj.ytjqy_pad.gather.Constants;
import com.grkj.ytjqy_pad.utils.common.BluetoothPermissionHelper;
import com.grkj.ytjqy_pad.utils.common.SPUtils;
import com.grkj.ytjqy_pad.utils.common.ToastUtil;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

// 仿系统设置的蓝牙设备页面，提供开关、搜索、配对、连接和断开功能
public class BluetoothDeviceListActivity extends SimpleActivity {

    private static final int REQUEST_BLUETOOTH_PERMISSIONS = 300;
    private static final int REQUEST_ENABLE_BLUETOOTH = 301;

    private BluetoothAdapter bluetoothAdapter;
    private BluetoothPermissionHelper permissionHelper;
    private SppBluetoothScale scaleHelper;
    private DeviceAdapter deviceAdapter;

    private Switch bluetoothSwitch;
    private TextView bluetoothSummary;
    private TextView scanStatus;
    private ProgressBar scanProgress;
    private TextView emptyView;

    private final List<BluetoothDevice> pairedDevices = new ArrayList<>();
    private final List<BluetoothDevice> availableDevices = new ArrayList<>();

    private boolean permissionGranted;
    private boolean receiverRegistered;
    private boolean updatingSwitch;
    private boolean connectionRequested;
    private String selectedAddress = "";
    private String selectedDeviceName = "";
    private String connectedAddress = "";
    private final Set<String> scaleDataAddresses = new HashSet<>();
    private String connectingAddress = "";
    private String pendingBondAddress = "";

    @Override
    protected int getLayout() {
        return R.layout.activity_bluetooth_device_list;
    }

    @Override
    protected void initEventAndData() {
        loadScaleDataAddresses();
        bluetoothSwitch = findViewById(R.id.switch_bluetooth);
        bluetoothSummary = findViewById(R.id.tv_bluetooth_summary);
        scanStatus = findViewById(R.id.tv_scan_status);
        scanProgress = findViewById(R.id.pb_scan);
        emptyView = findViewById(R.id.tv_empty);
        ListView deviceList = findViewById(R.id.lv_devices);

        deviceAdapter = new DeviceAdapter();
        deviceList.setAdapter(deviceAdapter);
        deviceList.setEmptyView(emptyView);
        deviceList.setOnItemClickListener((parent, view, position, id) -> {
            BluetoothDevice device = deviceAdapter.getDevice(position);
            if (device != null) {
                onDeviceClick(device);
            }
        });
        deviceList.setOnItemLongClickListener((parent, view, position, id) -> {
            BluetoothDevice device = deviceAdapter.getDevice(position);
            if (device == null) {
                return false;
            }
            showForgetDeviceDialog(device);
            return true;
        });

        findViewById(R.id.iv_back).setOnClickListener(v -> finish());
        findViewById(R.id.btn_scan).setOnClickListener(v -> startDiscovery());
        bluetoothSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> onBluetoothSwitchChanged(isChecked));

        registerBluetoothReceiver();
        bluetoothAdapter = BluetoothAdapter.getDefaultAdapter();
        if (bluetoothAdapter == null) {
            bluetoothSwitch.setEnabled(false);
            bluetoothSummary.setText("当前设备不支持蓝牙");
            emptyView.setText("当前设备不支持蓝牙");
            findViewById(R.id.btn_scan).setEnabled(false);
            return;
        }

        permissionHelper = new BluetoothPermissionHelper(this, new BluetoothPermissionHelper.Callback() {
            @Override
            public void onPermissionsGranted(int requestCode) {
                permissionGranted = true;
                initScaleHelper();
                updateBluetoothState();
                if (bluetoothAdapter.isEnabled()) {
                    loadPairedDevices();
                    startDiscovery();
                }
            }

            @Override
            public void onPermissionsDenied(int requestCode, List<String> deniedPermissions) {
                permissionGranted = false;
                bluetoothSwitch.setEnabled(false);
                bluetoothSummary.setText("需要蓝牙和位置权限");
                scanStatus.setText("授权后才能搜索和连接设备");
                emptyView.setText("请授予蓝牙和位置权限后重新进入页面");
                ToastUtil.showToast(mContext, "蓝牙权限未授予，无法搜索设备");
            }
        });
        permissionHelper.requestPermissions(REQUEST_BLUETOOTH_PERMISSIONS);
    }

    // 初始化蓝牙秤连接，连接成功回调只会在收到首包秤数据后触发
    private void initScaleHelper() {
        if (scaleHelper != null) {
            return;
        }
        scaleHelper = new SppBluetoothScale(getApplicationContext(), new SppBluetoothScale.Callback() {
            @Override
            public void onConnectionStateChange(boolean connected) {
                if (connected) {
                    connectedAddress = selectedAddress;
                    connectingAddress = "";
                    bluetoothSummary.setText("已连接：" + selectedDeviceName);
                } else if (!connectionRequested) {
                    connectedAddress = "";
                    connectingAddress = "";
                    updateBluetoothState();
                }
                refreshDevices();
            }

            @Override
            public void onWeightReceived(float weight, byte[] rawData) {
                // 每个设备首次收到有效数据时加入地磅集合，保存并刷新列表
                if (rawData != null && rawData.length > 0 && !TextUtils.isEmpty(connectedAddress)
                        && scaleDataAddresses.add(connectedAddress)) {
                    saveScaleDataAddresses();
                    refreshDevices();
                }
            }

            @Override
            public void onError(String error) {
                connectionRequested = false;
                connectedAddress = "";
                connectingAddress = "";
                refreshDevices();
//                ToastUtil.showToast(mContext, error);
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (permissionGranted && bluetoothAdapter != null) {
            updateBluetoothState();
            if (bluetoothAdapter.isEnabled()) {
                loadPairedDevices();
            }
        }
    }

    @Override
    protected void onStop() {
        stopDiscovery();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        stopDiscovery();
        if (receiverRegistered) {
            unregisterReceiver(bluetoothReceiver);
            receiverRegistered = false;
        }
        if (scaleHelper != null) {
            scaleHelper.release();
            scaleHelper = null;
        }
        super.onDestroy();
    }

    // 注册系统蓝牙状态和搜索广播
    private void registerBluetoothReceiver() {
        IntentFilter filter = new IntentFilter();
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED);
        filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
        filter.addAction(BluetoothDevice.ACTION_FOUND);
        filter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        registerReceiver(bluetoothReceiver, filter);
        receiverRegistered = true;
    }

    private final BroadcastReceiver bluetoothReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (action == null) {
                return;
            }
            switch (action) {
                case BluetoothAdapter.ACTION_STATE_CHANGED:
                    int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                    onBluetoothStateChanged(state);
                    break;
                case BluetoothAdapter.ACTION_DISCOVERY_STARTED:
                    scanProgress.setVisibility(View.VISIBLE);
                    scanStatus.setText("正在搜索附近的蓝牙设备...");
                    break;
                case BluetoothAdapter.ACTION_DISCOVERY_FINISHED:
                    scanProgress.setVisibility(View.GONE);
                    scanStatus.setText("搜索完成，可点击右侧重新搜索");
                    break;
                case BluetoothDevice.ACTION_FOUND:
                    BluetoothDevice foundDevice = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                    addAvailableDevice(foundDevice);
                    break;
                case BluetoothDevice.ACTION_BOND_STATE_CHANGED:
                    BluetoothDevice bondedDevice = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                    int bondState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR);
                    onBondStateChanged(bondedDevice, bondState);
                    break;
                default:
                    break;
            }
        }
    };

    @SuppressLint("MissingPermission")
    private void onBluetoothStateChanged(int state) {
        updateBluetoothState();
        if (state == BluetoothAdapter.STATE_ON) {
            loadPairedDevices();
            startDiscovery();
        } else if (state == BluetoothAdapter.STATE_OFF) {
            stopDiscovery();
            pairedDevices.clear();
            availableDevices.clear();
            connectedAddress = "";
            connectingAddress = "";
            pendingBondAddress = "";
            connectionRequested = false;
            if (scaleHelper != null) {
                scaleHelper.disconnect();
            }
            emptyView.setText("请先开启蓝牙");
            refreshDevices();
        }
    }

    // 根据系统蓝牙状态刷新开关和摘要，避免程序修改开关时重复触发事件
    @SuppressLint("MissingPermission")
    private void updateBluetoothState() {
        if (bluetoothAdapter == null) {
            return;
        }
        boolean enabled = permissionGranted && bluetoothAdapter.isEnabled();
        updatingSwitch = true;
        bluetoothSwitch.setChecked(enabled);
        updatingSwitch = false;
        bluetoothSwitch.setEnabled(permissionGranted);
        if (!permissionGranted) {
            bluetoothSummary.setText("需要蓝牙和位置权限");
        } else if (!enabled) {
            bluetoothSummary.setText("已关闭");
            scanStatus.setText("开启蓝牙后可搜索设备");
        } else if (TextUtils.isEmpty(connectedAddress)) {
            bluetoothSummary.setText("已开启");
        }
    }

    @SuppressLint("MissingPermission")
    private void onBluetoothSwitchChanged(boolean enabled) {
        if (updatingSwitch || bluetoothAdapter == null || !permissionGranted) {
            return;
        }
        if (enabled) {
            if (!bluetoothAdapter.isEnabled()) {
                startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQUEST_ENABLE_BLUETOOTH);
            }
        } else if (bluetoothAdapter.isEnabled()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // Android 13 起不允许普通应用直接关闭蓝牙，跳转系统蓝牙设置
                startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
            } else if (!bluetoothAdapter.disable()) {
                ToastUtil.showToast(mContext, "无法关闭蓝牙，请前往系统设置操作");
            }
        }
        updateBluetoothState();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_ENABLE_BLUETOOTH) {
            updateBluetoothState();
            if (resultCode == RESULT_OK) {
                loadPairedDevices();
                startDiscovery();
            }
        }
    }

    // 清空旧搜索结果并开始一轮经典蓝牙搜索
    @SuppressLint("MissingPermission")
    private void startDiscovery() {
        if (!permissionGranted || bluetoothAdapter == null || !bluetoothAdapter.isEnabled()) {
            ToastUtil.showToast(mContext, "请先开启蓝牙并授予相关权限");
            return;
        }
        if (bluetoothAdapter.isDiscovering()) {
            bluetoothAdapter.cancelDiscovery();
        }
        availableDevices.clear();
        refreshDevices();
        boolean started = bluetoothAdapter.startDiscovery();
        scanProgress.setVisibility(started ? View.VISIBLE : View.GONE);
        scanStatus.setText(started ? "正在搜索附近的蓝牙设备..." : "暂时无法搜索，请稍后重试");
    }

    @SuppressLint("MissingPermission")
    private void stopDiscovery() {
        if (permissionGranted && bluetoothAdapter != null && bluetoothAdapter.isDiscovering()) {
            bluetoothAdapter.cancelDiscovery();
        }
        if (scanProgress != null) {
            scanProgress.setVisibility(View.GONE);
        }
    }

    // 加载系统已配对设备，并从可用设备中排除已配对项
    @SuppressLint("MissingPermission")
    private void loadPairedDevices() {
        if (!permissionGranted || bluetoothAdapter == null || !bluetoothAdapter.isEnabled()) {
            return;
        }
        pairedDevices.clear();
        Set<BluetoothDevice> bondedDevices = bluetoothAdapter.getBondedDevices();
        if (bondedDevices != null) {
            pairedDevices.addAll(bondedDevices);
        }
        sortDevices(pairedDevices);
        for (int i = availableDevices.size() - 1; i >= 0; i--) {
            if (availableDevices.get(i).getBondState() == BluetoothDevice.BOND_BONDED) {
                availableDevices.remove(i);
            }
        }
        refreshDevices();
    }

    @SuppressLint("MissingPermission")
    private void addAvailableDevice(BluetoothDevice device) {
        if (device == null || device.getBondState() == BluetoothDevice.BOND_BONDED
                || containsDevice(availableDevices, device.getAddress())) {
            return;
        }
        availableDevices.add(device);
        sortDevices(availableDevices);
        refreshDevices();
    }

    private boolean containsDevice(List<BluetoothDevice> devices, String address) {
        for (BluetoothDevice device : devices) {
            if (TextUtils.equals(device.getAddress(), address)) {
                return true;
            }
        }
        return false;
    }

    private void sortDevices(List<BluetoothDevice> devices) {
        Collections.sort(devices, (left, right) -> getDeviceName(left).compareToIgnoreCase(getDeviceName(right)));
    }

    @SuppressLint("MissingPermission")
    private String getDeviceName(BluetoothDevice device) {
        String name = device.getName();
        return TextUtils.isEmpty(name) ? "未知设备" : name;
    }

    // 已配对设备点击连接，未配对设备点击后先发起系统配对
    @SuppressLint("MissingPermission")
    private void onDeviceClick(BluetoothDevice device) {
        if (!permissionGranted || bluetoothAdapter == null || !bluetoothAdapter.isEnabled()) {
            ToastUtil.showToast(mContext, "请先开启蓝牙并授予相关权限");
            return;
        }
        if (device.getBondState() == BluetoothDevice.BOND_BONDED) {
            connectOrDisconnect(device);
        } else {
            pairDevice(device);
        }
    }

    // 长按已配对设备弹出取消保存确认框，不影响普通点击连接操作
    @SuppressLint("MissingPermission")
    private void showForgetDeviceDialog(BluetoothDevice device) {
        if (device.getBondState() != BluetoothDevice.BOND_BONDED) {
            return;
        }
        new AlertDialog.Builder(mContext)
                .setTitle("取消保存设备？")
                .setMessage(getDeviceName(device) + "\n取消保存后，需要重新配对才能连接该设备。")
                .setNegativeButton("取消", null)
                .setPositiveButton("取消保存", (dialog, which) -> forgetDevice(device))
                .show();
    }

    // 解除系统配对，并清除当前连接状态及用于称重页自动连接的保存地址
    @SuppressLint("MissingPermission")
    private void forgetDevice(BluetoothDevice device) {
        stopDiscovery();
        String address = device.getAddress();
        try {
            Object result = device.getClass().getMethod("removeBond").invoke(device);
            if (!(result instanceof Boolean) || !(Boolean) result) {
                ToastUtil.showToast(mContext, "取消保存失败，请前往系统蓝牙设置操作");
                return;
            }
        } catch (Exception e) {
            ToastUtil.showToast(mContext, "当前系统不支持直接取消保存，请前往系统蓝牙设置操作");
            return;
        }

        if (TextUtils.equals(connectedAddress, address) || TextUtils.equals(connectingAddress, address)) {
            disconnectDevice();
        }
        if (TextUtils.equals(selectedAddress, address)) {
            selectedAddress = "";
            selectedDeviceName = "";
        }
        if (TextUtils.equals(pendingBondAddress, address)) {
            pendingBondAddress = "";
        }
        String savedAddress = (String) SPUtils.get(mContext, Constants.BLT_CONNECTED_ADDRESS, "");
        if (TextUtils.equals(savedAddress, address)) {
            SPUtils.remove(mContext, Constants.BLT_CONNECTED_ADDRESS);
        }
        if (scaleDataAddresses.remove(address)) {
            saveScaleDataAddresses();
        }
        for (int i = pairedDevices.size() - 1; i >= 0; i--) {
            if (TextUtils.equals(pairedDevices.get(i).getAddress(), address)) {
                pairedDevices.remove(i);
            }
        }
        refreshDevices();
        ToastUtil.showToast(mContext, "已取消保存：" + getDeviceName(device));
    }

    @SuppressLint("MissingPermission")
    private void pairDevice(BluetoothDevice device) {
        stopDiscovery();
        if (device.getBondState() == BluetoothDevice.BOND_BONDING) {
            pendingBondAddress = device.getAddress();
            refreshDevices();
            return;
        }
        pendingBondAddress = device.getAddress();
        if (!device.createBond()) {
            pendingBondAddress = "";
            ToastUtil.showToast(mContext, "无法发起配对，请确认设备处于可配对状态");
        } else {
            ToastUtil.showToast(mContext, "正在配对，请按设备提示确认");
        }
        refreshDevices();
    }

    @SuppressLint("MissingPermission")
    private void onBondStateChanged(BluetoothDevice device, int bondState) {
        if (device == null) {
            return;
        }
        loadPairedDevices();
        String address = device.getAddress();
        if (bondState == BluetoothDevice.BOND_BONDED && TextUtils.equals(pendingBondAddress, address)) {
            pendingBondAddress = "";
            refreshDevices();
            ToastUtil.showToast(mContext, "配对成功，点击设备开始连接");
        } else if (bondState == BluetoothDevice.BOND_NONE && TextUtils.equals(pendingBondAddress, address)) {
            pendingBondAddress = "";
            ToastUtil.showToast(mContext, "配对已取消或失败");
            refreshDevices();
        } else {
            refreshDevices();
        }
    }

    // 再次点击当前设备可取消连接或断开；切换设备时由连接类清理旧连接
    @SuppressLint("MissingPermission")
    private void connectOrDisconnect(BluetoothDevice device) {
        String address = device.getAddress();
        if (TextUtils.equals(connectedAddress, address) || TextUtils.equals(connectingAddress, address)) {
            disconnectDevice();
            return;
        }
        initScaleHelper();
        stopDiscovery();
        pendingBondAddress = "";
        connectionRequested = true;
        scaleHelper.disconnect();
        selectedAddress = address;
        selectedDeviceName = getDeviceName(device);
        connectedAddress = "";
        connectingAddress = address;
        SPUtils.put(mContext, Constants.BLT_CONNECTED_ADDRESS, address);
        refreshDevices();
        scaleHelper.connect(address);
    }

    private void disconnectDevice() {
        connectionRequested = false;
        if (scaleHelper != null) {
            scaleHelper.disconnect();
        }
        connectedAddress = "";
        connectingAddress = "";
        updateBluetoothState();
        refreshDevices();
    }

    private void loadScaleDataAddresses() {
        String savedAddresses = (String) SPUtils.get(mContext, Constants.BLT_SCALE_DATA_ADDRESSES, "");
        scaleDataAddresses.clear();
        if (!TextUtils.isEmpty(savedAddresses)) {
            Collections.addAll(scaleDataAddresses, TextUtils.split(savedAddresses, ";"));
        }
    }

    private void saveScaleDataAddresses() {
        if (scaleDataAddresses.isEmpty()) {
            SPUtils.remove(mContext, Constants.BLT_SCALE_DATA_ADDRESSES);
        } else {
            SPUtils.put(mContext, Constants.BLT_SCALE_DATA_ADDRESSES,
                    TextUtils.join(";", scaleDataAddresses));
        }
    }

    private void refreshDevices() {
        if (deviceAdapter != null) {
            deviceAdapter.setDevices(pairedDevices, availableDevices);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (permissionHelper != null) {
            permissionHelper.onRequestPermissionsResult(requestCode, permissions, grantResults);
        }
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private static class DeviceRow {
        static final int TYPE_HEADER = 0;
        static final int TYPE_DEVICE = 1;

        final int type;
        final String title;
        final BluetoothDevice device;

        DeviceRow(String title) {
            this.type = TYPE_HEADER;
            this.title = title;
            this.device = null;
        }

        DeviceRow(BluetoothDevice device) {
            this.type = TYPE_DEVICE;
            this.title = null;
            this.device = device;
        }
    }

    private static class DeviceViewHolder {
        TextView name;
        TextView address;
        TextView state;
    }

    // 将已配对和可用设备合并为带分组标题的单列表
    private class DeviceAdapter extends BaseAdapter {
        private final List<DeviceRow> rows = new ArrayList<>();

        void setDevices(List<BluetoothDevice> paired, List<BluetoothDevice> available) {
            rows.clear();
            if (!paired.isEmpty()) {
                rows.add(new DeviceRow("已配对的设备（" + paired.size() + "）"));
                for (BluetoothDevice device : paired) {
                    rows.add(new DeviceRow(device));
                }
            }
            if (!available.isEmpty()) {
                rows.add(new DeviceRow("可用设备（" + available.size() + "）"));
                for (BluetoothDevice device : available) {
                    rows.add(new DeviceRow(device));
                }
            }
            notifyDataSetChanged();
        }

        BluetoothDevice getDevice(int position) {
            if (position < 0 || position >= rows.size()) {
                return null;
            }
            return rows.get(position).device;
        }

        @Override
        public int getCount() {
            return rows.size();
        }

        @Override
        public DeviceRow getItem(int position) {
            return rows.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public int getViewTypeCount() {
            return 2;
        }

        @Override
        public int getItemViewType(int position) {
            return rows.get(position).type;
        }

        @Override
        public boolean isEnabled(int position) {
            return rows.get(position).type == DeviceRow.TYPE_DEVICE;
        }

        @Override
        @SuppressLint("MissingPermission")
        public View getView(int position, View convertView, ViewGroup parent) {
            DeviceRow row = getItem(position);
            if (row.type == DeviceRow.TYPE_HEADER) {
                TextView header;
                if (convertView instanceof TextView) {
                    header = (TextView) convertView;
                } else {
                    header = new TextView(mContext);
                    header.setLayoutParams(new AbsListView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, dp(44)));
                    header.setGravity(Gravity.CENTER_VERTICAL);
                    header.setPadding(dp(16), 0, dp(16), 0);
                    header.setTextSize(14);
                    header.setTextColor(getResources().getColor(R.color.colorFontB));
                }
                header.setText(row.title);
                return header;
            }

            DeviceViewHolder holder;
            if (convertView == null || !(convertView.getTag() instanceof DeviceViewHolder)) {
                convertView = LayoutInflater.from(mContext).inflate(R.layout.item_bluetooth_device, parent, false);
                holder = new DeviceViewHolder();
                holder.name = convertView.findViewById(R.id.tv_device_name);
                holder.address = convertView.findViewById(R.id.tv_device_address);
                holder.state = convertView.findViewById(R.id.tv_device_state);
                convertView.setTag(holder);
            } else {
                holder = (DeviceViewHolder) convertView.getTag();
            }

            BluetoothDevice device = row.device;
            String address = device.getAddress();
            holder.name.setText(getDeviceName(device)
                    + (scaleDataAddresses.contains(address) ? "（地磅）" : ""));
            holder.address.setText(address);
            if (TextUtils.equals(connectedAddress, address)) {
                holder.state.setText("已连接");
                holder.state.setTextColor(getResources().getColor(R.color.colorFontGreen));
            } else if (TextUtils.equals(connectingAddress, address)) {
                holder.state.setText("正在连接...");
                holder.state.setTextColor(getResources().getColor(R.color.colorPrimary));
            } else if (TextUtils.equals(pendingBondAddress, address)) {
                holder.state.setText("正在配对...");
                holder.state.setTextColor(getResources().getColor(R.color.colorPrimary));
            } else if (device.getBondState() == BluetoothDevice.BOND_BONDED) {
                holder.state.setText("已配对");
                holder.state.setTextColor(getResources().getColor(R.color.colorFontB));
            } else {
                holder.state.setText("点击配对");
                holder.state.setTextColor(getResources().getColor(R.color.colorFontB));
            }
            return convertView;
        }
    }
}
