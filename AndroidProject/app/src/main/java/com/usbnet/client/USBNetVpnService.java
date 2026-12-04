package com.usbnet.client;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Intent;
import android.net.VpnService;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

public class USBNetVpnService extends VpnService {
    public static volatile boolean isRunning = false;
    private ParcelFileDescriptor vpnInterface;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "STOP".equals(intent.getAction())) {
            stopVpn();
            return START_NOT_STICKY;
        }
        if (!isRunning) {
            startForegroundNotification();
            isRunning = true;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    runNativeTunnel();
                }
            }, "USBNet-NativeTunnel").start();
        }
        return START_STICKY;
    }

    private void startForegroundNotification() {
        String channelId = "usbnet_channel";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(channelId, "USBNet Service", NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
        Notification.Builder builder = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? new Notification.Builder(this, channelId)
                : new Notification.Builder(this);
        Notification notif = builder
                .setContentTitle("USBNet v4 Active")
                .setContentText("Full lwIP TCP + UDP-in-TCP USB reverse tether")
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .build();
        startForeground(1, notif);
    }

    private void runNativeTunnel() {
        try {
            Builder builder = new Builder();
            builder.setSession("USBNet");
            builder.setMtu(1500);
            builder.addAddress("10.0.0.2", 24);
            builder.addRoute("0.0.0.0", 0);
            builder.addDnsServer("8.8.8.8");
            builder.addDnsServer("1.1.1.1");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setMetered(false);
            }

            vpnInterface = builder.establish();
            if (vpnInterface == null) {
                stopVpn();
                return;
            }

            File configFile = new File(getCacheDir(), "tproxy.yml");
            String yaml =
                "tunnel:\n" +
                "  mtu: 1500\n" +
                "  ipv4: 10.0.0.2\n" +
                "socks5:\n" +
                "  port: 9876\n" +
                "  address: 127.0.0.1\n" +
                "  udp: 'tcp'\n" +
                "misc:\n" +
                "  task-stack-size: 81920\n" +
                "  tcp-read-write-timeout: 300000\n" +
                "  udp-read-write-timeout: 60000\n";
            try (FileOutputStream fos = new FileOutputStream(configFile)) {
                fos.write(yaml.getBytes(StandardCharsets.UTF_8));
            }

            NativeBridge.start(configFile.getAbsolutePath(), vpnInterface.getFd());
        } catch (Exception e) {
            e.printStackTrace();
        } finally {
            stopVpn();
        }
    }

    private void stopVpn() {
        if (!isRunning && vpnInterface == null) return;
        isRunning = false;
        try { NativeBridge.stop(); } catch (Throwable ignored) {}
        try { if (vpnInterface != null) vpnInterface.close(); } catch (Exception ignored) {}
        vpnInterface = null;
        stopForeground(true);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        stopVpn();
        super.onDestroy();
    }
}
