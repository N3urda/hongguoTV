// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.pico;

import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import org.json.JSONObject;
import org.qtproject.qt.android.bindings.QtActivity;

/** The default activity is still Qt; only an explicit cinema action uses Spatial SDK. */
public final class PicoQtActivity extends QtActivity {
    private static final int CINEMA = 26531;
    private static final String BRIDGE = "com.hongguotv.spatial";
    private static final ComponentName ENTRY = new ComponentName(BRIDGE, BRIDGE + ".CinemaEntryActivity");
    private volatile String result = "";
    private boolean inCinema;

    public boolean cinemaAvailable() {
        if (Build.VERSION.SDK_INT < 35 || !"swan".equals(Build.DEVICE)) return false;
        try {
            return getPackageManager().checkSignatures(getPackageName(), BRIDGE) == PackageManager.SIGNATURE_MATCH
                && getPackageManager().getActivityInfo(ENTRY, 0).enabled;
        } catch (PackageManager.NameNotFoundException ignored) { return false; }
    }

    public void launchCinema(String input) {
        if (inCinema) return;
        result = "";
        try {
            if (!cinemaAvailable()) throw new IllegalStateException("Cinema unavailable");
            inCinema = true;
            startActivityForResult(new Intent().setComponent(ENTRY).putExtra("request", input), CINEMA);
        } catch (RuntimeException ex) {
            inCinema = false;
            result = "{\"error\":true}";
        }
    }

    public String takeCinemaResult() {
        String out = result;
        result = "";
        return out;
    }

    @Override protected void onActivityResult(int request, int code, Intent data) {
        super.onActivityResult(request, code, data);
        if (request != CINEMA) return;
        inCinema = false;
        try {
            if (data == null) { result = "{\"error\":true}"; return; }
            JSONObject json = new JSONObject();
            json.put("position", data.getLongExtra("position", -1));
            json.put("playing", data.getBooleanExtra("playing", false));
            json.put("completed", data.getBooleanExtra("completed", false));
            json.put("error", code != RESULT_OK);
            result = json.toString();
        } catch (Exception ignored) { result = "{\"error\":true}"; }
    }
}
