package com.usbnet.client;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.VpnService;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

public class MainActivity extends Activity {
    private static final int VPN_REQUEST_CODE = 1001;
    private TextView statusText;
    private Button toggleBtn;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(Color.parseColor("#181A1F"));
        root.setPadding(60, 60, 60, 60);

        TextView title = new TextView(this);
        title.setText("USBNet Reverse Tether");
        title.setTextColor(Color.WHITE);
        title.setTextSize(22f);
        title.setTypeface(null, Typeface.BOLD);
        title.setGravity(Gravity.CENTER);
        root.addView(title);

        statusText = new TextView(this);
        statusText.setText("Disconnected");
        statusText.setTextColor(Color.parseColor("#FF7A7A"));
        statusText.setTextSize(16f);
        statusText.setGravity(Gravity.CENTER);
        statusText.setPadding(0, 40, 0, 60);
        root.addView(statusText);

        toggleBtn = new Button(this);
        toggleBtn.setText("CONNECT TO PC");
        toggleBtn.setTextColor(Color.WHITE);
        toggleBtn.setBackgroundColor(Color.parseColor("#007ACC"));
        toggleBtn.setTextSize(16f);
        toggleBtn.setPadding(60, 35, 60, 35);
        root.addView(toggleBtn);

        TextView hint = new TextView(this);
        hint.setText("1. Plug USB cable into PC\n2. Start USBNet.exe on Windows\n3. Tap Connect above");
        hint.setTextColor(Color.LTGRAY);
        hint.setTextSize(13f);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, 70, 0, 0);
        root.addView(hint);

        setContentView(root);

        toggleBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (USBNetVpnService.isRunning) {
                    Intent stopIntent = new Intent(MainActivity.this, USBNetVpnService.class);
                    stopIntent.setAction("STOP");
                    startService(stopIntent);
                    updateUi(false);
                } else {
                    Intent vpnIntent = VpnService.prepare(MainActivity.this);
                    if (vpnIntent != null) {
                        startActivityForResult(vpnIntent, VPN_REQUEST_CODE);
                    } else {
                        startVpn();
                    }
                }
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateUi(USBNetVpnService.isRunning);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == VPN_REQUEST_CODE && resultCode == RESULT_OK) {
            startVpn();
        }
    }

    private void startVpn() {
        Intent startIntent = new Intent(this, USBNetVpnService.class);
        startIntent.setAction("START");
        startService(startIntent);
        updateUi(true);
    }

    private void updateUi(boolean connected) {
        if (connected) {
            statusText.setText("Connected (Sharing PC Internet)");
            statusText.setTextColor(Color.parseColor("#5CE65C"));
            toggleBtn.setText("DISCONNECT");
            toggleBtn.setBackgroundColor(Color.parseColor("#BE3232"));
        } else {
            statusText.setText("Disconnected");
            statusText.setTextColor(Color.parseColor("#FF7A7A"));
            toggleBtn.setText("CONNECT TO PC");
            toggleBtn.setBackgroundColor(Color.parseColor("#007ACC"));
        }
    }
}