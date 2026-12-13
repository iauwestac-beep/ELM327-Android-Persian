package com.obddroid.services;

import android.annotation.SuppressLint;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.Handler;

import androidx.core.content.ContextCompat;
import androidx.preference.PreferenceManager;

import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.util.SerialInputOutputManager;
import com.obddroid.interfaces.TelegramWriter;
import com.obddroid.obd.ProtUtils;

import java.io.IOException;
import java.util.Objects;
import java.util.logging.Level;

/** USB OTG/USB-C serial communication service for ELM327 adapters. */
public class UsbCommService extends CommService implements TelegramWriter {
    private static UsbSerialPort sPort;
    private UsbDeviceConnection mUsbConnection;
    private SerialInputOutputManager mSerialIoManager;
    private boolean mPermissionReceiverRegistered;

    public static final String INTENT_ACTION_GRANT_USB = ".GRANT_USB";
    public static final String PREF_KEY_BAUDRATE = "comm_baudrate";
    public static final int DEFAULT_BAUDRATE = 38400;

    private final SerialInputOutputManager.Listener mListener =
            new SerialInputOutputManager.Listener() {
                private String message = "";

                @Override
                public void onRunError(Exception e) {
                    log.log(Level.SEVERE, "USB serial I/O stopped", e);
                    stop();
                }

                @Override
                public void onNewData(final byte[] data) {
                    log.finer("RX: " + ProtUtils.hexDumpBuffer(new String(data).toCharArray()));
                    for (byte chr : data) {
                        switch (chr) {
                            case 32:
                                break;
                            case '>':
                                message += (char) chr;
                                // ELM327 prompt terminates the response.
                            case 10:
                            case 13:
                                try {
                                    if (!message.isEmpty()) {
                                        elm.handleTelegram(message.toCharArray());
                                    }
                                } catch (Exception ex) {
                                    log.log(Level.WARNING, "handleTelegram", ex);
                                }
                                message = "";
                                break;
                            default:
                                message += (char) chr;
                                break;
                        }
                    }
                }
            };

    private final BroadcastReceiver mUsbPermissionReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!getPermissionAction().equals(intent.getAction())) return;
            unregisterUsbPermissionReceiver();

            UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
            if (granted && device != null && sPort != null) {
                log.info("USB permission granted for ELM327: " + device.getDeviceName());
                openPort();
            } else {
                log.warning("USB permission denied for ELM327 adapter");
                connectionFailed();
            }
        }
    };

    public UsbCommService(Context context, Handler handler) {
        super(context, handler);
        elm.addTelegramWriter(this);
    }

    private String getPermissionAction() {
        return mContext.getPackageName() + INTENT_ACTION_GRANT_USB;
    }

    private void setDevice(UsbSerialPort port) {
        sPort = port;
    }

    @Override
    public void connect(Object device, boolean secure) {
        if (!(device instanceof UsbSerialPort)) {
            log.warning("USB connection requested with an invalid serial port");
            connectionFailed();
            return;
        }
        setState(STATE.CONNECTING);
        setDevice((UsbSerialPort) device);
        start();
    }

    @SuppressLint("DefaultLocale")
    private int getPrefsInt(String key, int defaultValue) {
        int result = defaultValue;
        try {
            SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(mContext);
            result = Integer.parseInt(Objects.requireNonNull(
                    prefs.getString(key, String.valueOf(defaultValue))));
        } catch (Exception ex) {
            log.severe(String.format("Preference '%s'(%d): %s", key, result, ex));
        }
        return result;
    }

    private int getBaudRate() {
        return getPrefsInt(PREF_KEY_BAUDRATE, DEFAULT_BAUDRATE);
    }

    @Override
    public void start() {
        if (sPort == null) {
            connectionFailed();
            return;
        }

        UsbManager usbManager = (UsbManager) mContext.getSystemService(Context.USB_SERVICE);
        if (usbManager == null) {
            connectionFailed();
            return;
        }

        UsbDevice device = sPort.getDriver().getDevice();
        if (!usbManager.hasPermission(device)) {
            registerUsbPermissionReceiver();
            PendingIntent permissionIntent = PendingIntent.getBroadcast(
                    mContext,
                    0,
                    new Intent(getPermissionAction()),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            usbManager.requestPermission(device, permissionIntent);
            // requestPermission is asynchronous. Do not report failure here;
            // the receiver will open the port after the user grants access.
            log.info("Waiting for USB permission before opening ELM327 port");
            return;
        }

        openPort();
    }

    private void registerUsbPermissionReceiver() {
        if (mPermissionReceiverRegistered) return;
        IntentFilter filter = new IntentFilter(getPermissionAction());
        ContextCompat.registerReceiver(
                mContext,
                mUsbPermissionReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED);
        mPermissionReceiverRegistered = true;
    }

    private void unregisterUsbPermissionReceiver() {
        if (!mPermissionReceiverRegistered) return;
        try {
            mContext.unregisterReceiver(mUsbPermissionReceiver);
        } catch (IllegalArgumentException ignored) {
            // Already unregistered by the Android lifecycle.
        }
        mPermissionReceiverRegistered = false;
    }

    private void openPort() {
        if (sPort == null) return;
        UsbManager usbManager = (UsbManager) mContext.getSystemService(Context.USB_SERVICE);
        if (usbManager == null) {
            connectionFailed();
            return;
        }

        UsbDeviceConnection connection = usbManager.openDevice(sPort.getDriver().getDevice());
        if (connection == null) {
            log.warning("Unable to open USB device; permission may have been revoked");
            connectionFailed();
            return;
        }
        mUsbConnection = connection;

        try {
            sPort.open(connection);
            sPort.setParameters(getBaudRate(), 8, UsbSerialPort.STOPBITS_1,
                    UsbSerialPort.PARITY_NONE);
            sPort.setDTR(true);
            sPort.setRTS(true);

            log.info("Starting ELM327 USB serial I/O manager");
            mSerialIoManager = new SerialInputOutputManager(sPort, mListener);
            mSerialIoManager.start();
            connectionEstablished(sPort.toString());
        } catch (IOException | RuntimeException e) {
            log.log(Level.SEVERE, "Error setting up ELM327 USB port", e);
            try {
                sPort.close();
            } catch (IOException ignored) {
                // Ignore cleanup failure.
            }
            if (mUsbConnection != null) {
                mUsbConnection.close();
                mUsbConnection = null;
            }
            connectionFailed();
            sPort = null;
        }
    }

    @Override
    public void stop() {
        unregisterUsbPermissionReceiver();
        elm.removeTelegramWriter(this);

        if (mSerialIoManager != null) {
            log.info("Stopping USB serial I/O manager");
            mSerialIoManager.stop();
            mSerialIoManager = null;
            connectionLost();
        }
        if (sPort != null) {
            try {
                sPort.close();
            } catch (IOException ignored) {
                // Ignore cleanup failure.
            }
        }
        if (mUsbConnection != null) {
            mUsbConnection.close();
            mUsbConnection = null;
        }
    }

    @Override
    public void write(byte[] out) {
        log.finer("TX: " + ProtUtils.hexDumpBuffer(new String(out).toCharArray()));
        try {
            if (sPort == null) throw new IOException("USB serial port is not connected");
            sPort.write(out, 0);
        } catch (Exception ex) {
            log.log(Level.SEVERE, "USB TX error", ex);
            connectionLost();
        }
    }

    @Override
    public int writeTelegram(char[] buffer) {
        String telegram = String.valueOf(buffer) + "\r";
        write(telegram.getBytes());
        return buffer.length;
    }

    @Override
    public int writeTelegram(char[] buffer, int type, Object id) {
        return writeTelegram(buffer);
    }
}
