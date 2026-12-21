package com.grkj.module_hardware.weight;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.widget.Toast;

import com.grkj.module_hardware.utils.SPUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

// 经典蓝牙（SPP）秤工具类（支持定时查询 + 数据节流 + 自动重连）
//
// 功能特性：
// 1. 连接 SPP 蓝牙设备，自动读取数据。
// 2. 支持定时发送查询指令（主动查询模式）。
// 3. 支持数据节流：无论设备推送频率多高，都可按固定间隔回调最新重量。
// 4. 有连接成功记录的设备，连接失败后自动重连（间隔 1 秒，最多重连 5 次）。
//
// 整体蓝牙连接流程：
// 1. 页面调用 connect(deviceAddress)，取消旧重连任务、断开旧连接，并校验蓝牙状态和设备地址。
// 2. startConnectThread() 通过 isConnecting 防止并发连接，在子线程中执行 connectSocket()。
// 3. connectSocket() 使用标准 SPP UUID 创建 RFCOMM Socket，连接成功后获取输入流和输出流。
// 4. Socket 建立后保存成功标记，并通过 startReadThread() 持续接收秤数据。
// 5. handleReceivedData() 收到首包数据后才回调连接成功并立即回调重量，后续数据按节流间隔回调最新值。
// 6. Socket 建立后启动 5 秒首包超时检测，超时关闭 Socket 以解除读取阻塞，并进入自动重连。
// 7. 连接、读取或首包超时失败后，仅对曾成功连接的设备自动重连，每次间隔 1 秒，最多重连 5 次。
// 8. 主动断开时调用 disconnect()；页面销毁时调用 release()，释放连接、线程、调度任务和回调。
//
// @author seny
// @version 3.1
public class SppBluetoothScale {
    private static final String TAG = "SppBluetoothScale";

    // 标准 SPP 服务 UUID
    private static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
//    private static final UUID SPP_UUID = UUID.fromString("0000fff1-0000-1000-8000-00805F9B34FB");

    // Socket 建立后等待首包秤数据的最长时间
    private static final long NO_DATA_TIMEOUT_MS = 5000;

    // Android 上下文，用于持久化保存是否曾连接成功的标记
    private final Context context;
    // 页面回调，用于通知连接状态、重量数据和错误信息
    private Callback callback;
    // 主线程 Handler，保证页面回调在主线程执行
    private Handler mainHandler;
    // 系统蓝牙适配器，用于检查蓝牙状态并获取远程设备
    private BluetoothAdapter bluetoothAdapter;

    // 当前目标蓝牙设备
    private BluetoothDevice device;
    // SPP RFCOMM 连接 Socket
    private BluetoothSocket socket;
    // 用于接收秤数据的输入流
    private InputStream inputStream;
    // 用于发送查询指令的输出流
    private OutputStream outputStream;
    // 持续阻塞读取输入流的子线程
    private Thread readThread;
    // 当前连接状态，使用 volatile 保证多线程可见性
    private volatile boolean isConnected = false;
    // 首包数据标记，首包不节流以便页面尽快显示重量；volatile 保证超时线程可见
    private volatile boolean isFirstData = true;

    // 可选的自定义数据解析器，未设置时使用默认解析规则
    private DataParser dataParser;

    // 定时查询相关
    private ScheduledExecutorService queryScheduler;

    // 数据节流相关
    // 回调间隔，单位毫秒；为 0 时表示不节流
    private long throttleIntervalMs = 0;
    // 最近一次解析出的重量和原始数据，供延迟节流任务使用
    private volatile float latestWeight = -1f;
    private volatile byte[] latestRawData;
    // 防止重复提交多个节流任务
    private final AtomicBoolean throttleScheduled = new AtomicBoolean(false);
    // 到达节流时间后，仅回调当前最新的一条数据
    private final Runnable throttleRunnable = () -> {
        throttleScheduled.set(false);
        if (callback != null && latestRawData != null) {
            callback.onWeightReceived(latestWeight, latestRawData);
        }
    };

    // ========== 自动重连相关 ==========
    private String lastDeviceAddress;                     // 最后一次连接的设备地址
    private ScheduledExecutorService reconnectExecutor;   // 重连任务调度器
    private ScheduledFuture<?> reconnectFuture;           // 当前待执行的重连任务
    private final AtomicBoolean isConnecting = new AtomicBoolean(false); // 防止并发连接
    // 防止无数据超时与读取异常重复处理同一次连接失败
    private final AtomicBoolean isHandlingFailure = new AtomicBoolean(false);
    private final Object reconnectLock = new Object();    // 重连任务同步锁

    // 本次连续重连已执行的次数，收到首包秤数据后清零
    private int reconnectCount = 0;
    private volatile boolean hasConnectedOnce = false; // 是否有连接成功的记录（仅成功连接过才允许自动重连）

    // 页面事件回调接口，实现类可据此更新连接状态和重量显示
    public interface Callback {
        // 收到首包秤数据后回调 true，主动断开时回调 false
        // 避免仅 Socket 建立成功、但设备未返回秤数据时就提示已连接
        void onConnectionStateChange(boolean connected);

        // 收到并解析重量数据时回调，rawData 为本次原始报文
        void onWeightReceived(float weight, byte[] rawData);

        // 蓝牙不可用、连接失败或通信异常时回调
        void onError(String error);
    }

    // 自定义重量解析接口，用于适配不同蓝牙秤的报文协议
    public interface DataParser {
        float parseWeight(byte[] data);
    }

    // 创建蓝牙秤管理器，初始化主线程回调、蓝牙适配器和本地连接记录
    public SppBluetoothScale(Context context, Callback callback) {
        this.context = context;
        this.callback = callback;
        this.mainHandler = new Handler(Looper.getMainLooper());
        this.bluetoothAdapter = BluetoothAdapter.getDefaultAdapter();

        // 恢复历史连接成功标记，决定后续断线时是否允许自动重连
        hasConnectedOnce = (boolean) SPUtils.get(context, "hasConnectedOnce", false);

        // 默认每 2 秒回调一次最新重量
        setThrottleInterval(2);
    }

    // 设置自定义重量解析器；传 null 时恢复使用默认解析规则
    public void setDataParser(DataParser parser) {
        this.dataParser = parser;
    }

    // 设置重量回调节流间隔，单位秒；小于等于 0 表示不节流
    public void setThrottleInterval(long seconds) {
        this.throttleIntervalMs = seconds > 0 ? seconds * 1000 : 0;
    }

    // 返回当前 Socket 通信状态
    public boolean isConnected() {
        return isConnected;
    }

    // 连接到指定 MAC 地址的设备（主动调用时，会取消当前所有重连任务并断开已有连接）
    // deviceAddress 为已配对蓝牙秤的 MAC 地址，实际连接在独立子线程中执行
    public void connect(String deviceAddress) {
        // 取消任何正在进行的重连任务
        cancelReconnect();
        // 如果已有连接，主动断开
        if (isConnected) {
            disconnect();
        }
        // 保存地址，供重连使用
        this.lastDeviceAddress = deviceAddress;

        if (bluetoothAdapter == null) {
            postError("设备不支持蓝牙");
            return;
        }
        if (!bluetoothAdapter.isEnabled()) {
            postError("蓝牙未开启");
            return;
        }

        device = bluetoothAdapter.getRemoteDevice(deviceAddress);
        if (device == null) {
            postError("无效的设备地址");
            return;
        }

        // 开始连接（在独立线程中执行）
        startConnectThread();
    }

    // 主动断开连接，并取消所有重连任务
    // 断开后不会再自动重连，直到再次调用 connect()
    public void disconnect() {
        cancelReconnect();           // 取消待执行的重连
        closeAndCleanup(true);       // 关闭资源并通知状态变化
    }

    // 释放所有资源（关闭 Socket、停止读取线程、停止定时查询）
    // notifyDisconnect 表示是否回调 onConnectionStateChange(false)
    private void closeAndCleanup(boolean notifyDisconnect) {
        // 停止定时查询
        stopPeriodicQuery();

        // 中断读取线程
        if (readThread != null) {
            readThread.interrupt();
            readThread = null;
        }

        // 关闭 Socket 及相关流
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException e) {
                Log.e(TAG, "关闭 Socket 异常", e);
            }
            socket = null;
        }
        inputStream = null;
        outputStream = null;

        // 重置标志
        isConnected = false;
        isFirstData = true;

        // 取消首包超时检测，防止主动断开后仍然触发重连
        cancelNoDataTimeout();

        if (mainHandler != null) {
            // 清除节流任务
            mainHandler.removeCallbacks(throttleRunnable);
        }

        throttleScheduled.set(false);

        if (notifyDisconnect) {
            postConnectionState(false);
        }
    }

    // 启动一个连接线程（实际执行连接操作）
    // 通过 CAS 将 isConnecting 从 false 改为 true，避免重连与手动连接并发执行
    private void startConnectThread() {
        // 防止多个连接线程同时运行
        if (!isConnecting.compareAndSet(false, true)) {
            Log.d(TAG, "已有连接线程正在执行，忽略本次请求");
            return;
        }
        new Thread(() -> {
            try {
                connectSocket();
            } finally {
                isConnecting.set(false);
            }
        }).start();
    }

    // 释放所有资源，清除回调，断开连接（用于页面销毁时）
    // 调用后不应再继续使用当前实例，避免空回调或空 Handler
    public void release() {
        this.callback = null;          // 避免内存泄漏
        disconnect();                  // 断开连接并释放资源
        if (mainHandler != null) {
            mainHandler.removeCallbacksAndMessages(null);
            mainHandler = null;
        }
    }

    // 执行实际的 Socket 连接操作（在子线程中运行）
    // Socket 建立成功仅表示通信通道可用，连接成功回调延迟到收到首包秤数据时执行
    @SuppressLint("MissingPermission")
    private void connectSocket() {
        // 每次新的连接尝试都允许独立处理一次失败
        isHandlingFailure.set(false);
        try {
            socket = device.createRfcommSocketToServiceRecord(SPP_UUID);
            socket.connect();
            inputStream = socket.getInputStream();
            outputStream = socket.getOutputStream();

            // 连接成功，取消任何待执行的重连任务
            cancelReconnect();

            isConnected = true;
            isFirstData = true;
            hasConnectedOnce = true;
            SPUtils.put(context, "hasConnectedOnce", true);

            // 此处不回调 onConnectionStateChange(true)，由首包数据确认蓝牙秤可用
            // 先启动首包超时检测，再启动阻塞读取，避免无数据时一直等待
            startNoDataTimeout();
            startReadThread();
        } catch (IOException e) {
            Log.e(TAG, "连接失败", e);
            reconnect();

        }
    }

    // 统一处理连接失败、读取异常和首包无数据超时
    private void reconnect() {
        // 超时关闭 Socket 会同时唤醒读取线程，这里保证同一次失败只处理一次
        if (!isHandlingFailure.compareAndSet(false, true)) {
            Log.d(TAG, "当前连接失败已处理，忽略重复重连请求");
            return;
        }
        if (hasConnectedOnce && reconnectCount < 5 && callback != null && socket!=null) { //有成功连接记录时，重连5次
            postError("连接失败，尝试重新连接...(" + (reconnectCount + 1) + "/5)");
            // 清理本次失败产生的资源（不通知断开，因为状态本来就是断开）
            closeAndCleanup(false);
            // 调度 1 秒后自动重连
            scheduleReconnect();
            reconnectCount++;
        } else {
            reconnectCount = 0;
            // 不再重试时也要关闭 Socket，解除可能仍阻塞的读取线程
            closeAndCleanup(false);
            postError("连接失败，请检查是否打开蓝牙地磅！");
        }

    }

    // 启动读取线程（持续监听输入流）
    private void startReadThread() {
        readThread = new Thread(() -> {
            byte[] buffer = new byte[1024];
            int len;
            while (isConnected && !Thread.currentThread().isInterrupted()) {
                try {
                    len = inputStream.read(buffer);
                    if (len > 0) {
                        byte[] data = new byte[len];
                        System.arraycopy(buffer, 0, data, 0, len);
                        handleReceivedData(data);
                    }
                } catch (IOException e) {
                    Log.e(TAG, "读取数据异常", e);
                    // 主动清理或超时重连会中断线程并关闭 Socket，此时无需重复处理
                    if (isConnected && !Thread.currentThread().isInterrupted()) {
                        reconnect();
                    }
                }
            }
        });
        readThread.start();
    }

    // 启动首包无数据超时检测，避免 InputStream.read() 在无数据时无限阻塞
    private void startNoDataTimeout() {
        if (mainHandler != null) {
            mainHandler.removeCallbacks(noDataTimeoutRunnable);
            mainHandler.postDelayed(noDataTimeoutRunnable, NO_DATA_TIMEOUT_MS);
        }
    }

    // 收到首包数据或清理连接时取消超时检测
    private void cancelNoDataTimeout() {
        if (mainHandler != null) {
            mainHandler.removeCallbacks(noDataTimeoutRunnable);
        }
    }

    // 超时仅处理尚未收到首包数据的连接；关闭 Socket 后由统一失败流程调度重连
    private final Runnable noDataTimeoutRunnable = () -> {
        if (isConnected && isFirstData) {
            Log.e(TAG, "Socket 已连接，但 " + NO_DATA_TIMEOUT_MS + "ms 内未收到秤数据");
            reconnect();
        }
    };

    // ========== 自动重连相关方法 ==========

    // 取消所有待执行的重连任务
    private void cancelReconnect() {
        synchronized (reconnectLock) {
            if (reconnectFuture != null) {
                reconnectFuture.cancel(false);
                reconnectFuture = null;
            }
            if (reconnectExecutor != null) {
                reconnectExecutor.shutdownNow();
                reconnectExecutor = null;
            }
        }
    }

    // 调度 1 秒后执行重连
    private void scheduleReconnect() {
        // 没有连接成功的记录，不进行自动重连
        if (!hasConnectedOnce) {
            return;
        }
        // 如果已经连接，不需要重连
        if (isConnected) {
            return;
        }
        // 如果没有保存设备地址，无法重连
        if (lastDeviceAddress == null) {
            return;
        }
        synchronized (reconnectLock) {
            if (reconnectExecutor == null || reconnectExecutor.isShutdown()) {
                reconnectExecutor = Executors.newSingleThreadScheduledExecutor();
            }
            // 取消之前的重连任务（如果有）
            if (reconnectFuture != null) {
                reconnectFuture.cancel(false);
            }
            reconnectFuture = reconnectExecutor.schedule(() -> {
                // 重连前再次确认连接状态和地址
                if (!isConnected && lastDeviceAddress != null && !isConnecting.get()) {
                    Log.d(TAG, "开始自动重连...");
                    // 重新获取设备对象
                    if (bluetoothAdapter != null) {
                        device = bluetoothAdapter.getRemoteDevice(lastDeviceAddress);
                        if (device != null) {
                            startConnectThread();
                        } else {
                            postError("自动重连失败：无效的设备地址");
                        }
                    } else {
                        postError("自动重连失败：蓝牙适配器不可用");
                    }
                }
            }, 1, TimeUnit.SECONDS);
        }
    }

    // ========== 其他原有方法（未做重大修改） ==========

    public void send(String data) throws IOException {
        if (outputStream != null && isConnected) {
            outputStream.write(data.getBytes());
        } else {
            throw new IOException("连接未建立或已断开");
        }
    }

    public void startPeriodicQuery(long intervalSeconds, String command) {
        stopPeriodicQuery();
        queryScheduler = Executors.newSingleThreadScheduledExecutor();
        queryScheduler.scheduleAtFixedRate(() -> {
            if (isConnected && outputStream != null) {
                try {
                    outputStream.write(command.getBytes());
                } catch (IOException e) {
                    postError("发送查询命令失败: " + e.getMessage());
                }
            }
        }, 0, intervalSeconds, TimeUnit.SECONDS);
    }

    public void stopPeriodicQuery() {
        if (queryScheduler != null) {
            queryScheduler.shutdown();
            queryScheduler = null;
        }
    }

    // 处理收到的秤数据，首包用于确认蓝牙秤已连接，后续数据按节流策略回调
    private void handleReceivedData(byte[] data) {
        // 收到任意原始数据即证明设备有数据返回，取消首包超时检测
        cancelNoDataTimeout();
        float weight;
        if (dataParser != null) {
            weight = dataParser.parseWeight(data);
        } else {
            weight = defaultParseWeight(data);
        }

        latestWeight = weight;
        latestRawData = data;

        if (mainHandler != null) {
            if (isFirstData) {
                // 首次收到数据才通知页面蓝牙秤已连接，且每次连接仅通知一次
                postConnectionState(true);
                isFirstData = false;
                // 只有实际收到秤数据后才认为本次连接有效，并清零连续重连次数
                reconnectCount = 0;
                isHandlingFailure.set(false);
                mainHandler.post(() -> {
                    if (callback != null) {
                        callback.onWeightReceived(weight, data);
                    }
                });
            } else {
                if (throttleIntervalMs > 0) {
                    if (throttleScheduled.compareAndSet(false, true)) {
                        mainHandler.postDelayed(throttleRunnable, throttleIntervalMs);
                    }
                } else {
                    mainHandler.post(() -> {
                        if (callback != null) {
                            callback.onWeightReceived(weight, data);
                        }
                    });
                }
            }
        }


    }

    @SuppressLint("MissingPermission")
    private float defaultParseWeight(byte[] data) {
        try {
            String rawString = new String(data, "UTF-8");
            if (device != null && TextUtils.equals(device.getName(), "WF610A")) {//处理外接蓝牙WF610A
                String str = rawString.trim();

                if (str.contains("*8")) { //值不稳定时
                    str = str.replace("*8", "*0");
                }

                if (str.contains("*2")) {//负数时
                    str = "0";
                }
                if (str.contains("*0")) {
                    if (str.contains("\r")) {//有多条数据返回时，取\r前面的的一条数据，并将最后一位0去掉
                        str = str.substring(0, str.indexOf("0\r")).replaceAll("\\D+", "");
                        str = new BigDecimal(str).toString();
                    } else {
                        str = str.replaceAll("\\D+", "");
                        str = str.substring(0, str.length() - 1);
                    }
                }


                if (str.length() == 10 && str.contains("+0")) {
                    str = str.substring(1, str.length() - 3);
                }

                if (str.length() == 10) {
                    str = str.substring(1, str.length() - 4);
                }

                return Float.parseFloat(str);
            } else if (device != null && TextUtils.equals(device.getName(), "BT-YH")) {//处理耀华蓝牙表头
                String str = getBetweenEquals(rawString);
                String reversed = new StringBuilder(str).reverse().toString();
                return Float.parseFloat(reversed);
            } else {//通讯格式 0:耀华A7通讯协议数据格式:1kg"=000.100" 倒装
                if (rawString.length() >= 8) {
                    String sub = rawString.substring(1, 8);
                    String reversed = new StringBuilder(sub).reverse().toString();
                    return Float.parseFloat(reversed);
                }
            }
        } catch (UnsupportedEncodingException | NumberFormatException |
                 StringIndexOutOfBoundsException e) {
            Log.e(TAG, "默认解析失败", e);
        }
        return -1f;
    }

    private void postConnectionState(boolean connected) {
        if (mainHandler != null) {
            mainHandler.post(() -> {
                if (callback != null) callback.onConnectionStateChange(connected);
            });
        }
    }

    public static String getBetweenEquals(String str) {
        int first = str.indexOf('=');          // 第一个 = 的位置
        if (first == -1) return "";            // 没有等号
        int second = str.indexOf('=', first + 1); // 第二个 = 的位置
        if (second == -1) return "";            // 只有一个等号
        return str.substring(first + 1, second); // 提取两个等号之间的内容
    }


    private void postError(String error) {

        if (mainHandler != null) {
            mainHandler.post(() -> {
                if (callback != null) callback.onError(error);
            });
        }


    }
}