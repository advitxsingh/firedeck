package com.firedeck.home;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class AppCatalog {

    public static final List<String> FAVORITE_ORDER = Arrays.asList(
            "com.amazon.firetv.youtube",
            "in.startv.hotstar",
            "com.onemainstream.sonyliv.android",
            "com.fancode.tv",
            "com.formulaone.production",
            "com.spotify.tv.android",
            "com.discoveryplus.tv.fire",
            "com.omarchy.cnbcawaaz",
            "com.aajtak.firetv",
            "com.abp.firetv",
            "com.vp.aajkikhabar",
            "com.july.ndtv",
            "com.indiatoday.firetv",
            "com.ted.android.tv",
            "com.haystack.android"
    );

    private static final Set<String> HIDDEN_PACKAGES = new HashSet<>(Arrays.asList(
            "com.firedeck.home",
            "com.omarchytv.home",
            "tv.dumbtv.home",
            "zank.remote",
            "zank.remote.plugin",
            "zank.remote.plugin.test",
            "com.fluxii.android.mousetoggleforfiretv",
            "com.amazon.tv.launcher"
    ));

    private final Context context;
    private final Map<String, byte[]> iconCache = new HashMap<>();
    private final Map<String, byte[]> bannerCache = new HashMap<>();

    public AppCatalog(Context context) {
        this.context = context.getApplicationContext();
    }

    public JSONArray getAppsJson() {
        PackageManager pm = context.getPackageManager();
        Map<String, ResolveInfo> found = new LinkedHashMap<>();

        Intent leanback = new Intent(Intent.ACTION_MAIN);
        leanback.addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER);
        for (ResolveInfo ri : pm.queryIntentActivities(leanback, 0)) {
            if (ri.activityInfo != null) {
                found.put(ri.activityInfo.packageName, ri);
            }
        }

        Intent launcher = new Intent(Intent.ACTION_MAIN);
        launcher.addCategory(Intent.CATEGORY_LAUNCHER);
        for (ResolveInfo ri : pm.queryIntentActivities(launcher, 0)) {
            if (ri.activityInfo != null && !found.containsKey(ri.activityInfo.packageName)) {
                found.put(ri.activityInfo.packageName, ri);
            }
        }

        List<ResolveInfo> list = new ArrayList<>();
        for (Map.Entry<String, ResolveInfo> e : found.entrySet()) {
            String pkg = e.getKey();
            if (HIDDEN_PACKAGES.contains(pkg)) continue;
            if (pkg.startsWith("com.amazon.rialto.") && !pkg.contains("webapp")) continue;
            list.add(e.getValue());
        }

        final Map<String, String> labels = new HashMap<>();
        for (ResolveInfo ri : list) {
            labels.put(ri.activityInfo.packageName, safeLabel(pm, ri));
        }

        Collections.sort(list, new Comparator<ResolveInfo>() {
            @Override
            public int compare(ResolveInfo a, ResolveInfo b) {
                String pa = a.activityInfo.packageName;
                String pb = b.activityInfo.packageName;
                int ia = FAVORITE_ORDER.indexOf(pa);
                int ib = FAVORITE_ORDER.indexOf(pb);
                if (ia >= 0 && ib >= 0) return Integer.compare(ia, ib);
                if (ia >= 0) return -1;
                if (ib >= 0) return 1;
                String la = labels.get(pa);
                String lb = labels.get(pb);
                return la.compareToIgnoreCase(lb);
            }
        });

        JSONArray arr = new JSONArray();
        for (ResolveInfo ri : list) {
            try {
                String pkg = ri.activityInfo.packageName;
                ApplicationInfo ai = ri.activityInfo.applicationInfo;
                boolean isSystem = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                // Keep third-party apps + key curated apps
                if (isSystem && !FAVORITE_ORDER.contains(pkg) && !pkg.equals("com.amazon.tv.settings.v2") && !pkg.equals("com.amazon.avod")) {
                    continue;
                }
                String label = labels.get(pkg);
                JSONObject o = new JSONObject();
                o.put("pkg", pkg);
                o.put("label", label);
                o.put("favorite", FAVORITE_ORDER.contains(pkg));
                o.put("hasBanner", ri.activityInfo.getBannerResource() != 0 || ai.banner != 0);
                o.put("category", guessCategory(pkg, label));
                arr.put(o);
            } catch (Exception ignored) {}
        }
        return arr;
    }

    public byte[] getAppIconPng(String pkg, boolean preferBanner) {
        Map<String, byte[]> cache = preferBanner ? bannerCache : iconCache;
        synchronized (cache) {
            if (cache.containsKey(pkg)) return cache.get(pkg);
        }
        try {
            PackageManager pm = context.getPackageManager();
            Drawable d = null;
            if (preferBanner) {
                Intent lb = pm.getLeanbackLaunchIntentForPackage(pkg);
                if (lb != null && lb.getComponent() != null) {
                    try { d = pm.getActivityBanner(lb.getComponent()); } catch (Exception ignored) {}
                }
                if (d == null) {
                    try { d = pm.getApplicationBanner(pkg); } catch (Exception ignored) {}
                }
            }
            if (d == null) {
                d = pm.getApplicationIcon(pkg);
            }
            int w = preferBanner ? 320 : 128;
            int h = preferBanner ? 180 : 128;
            Bitmap bmp = drawableToBitmap(d, w, h);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.PNG, 90, baos);
            byte[] bytes = baos.toByteArray();
            synchronized (cache) {
                cache.put(pkg, bytes);
            }
            return bytes;
        } catch (Exception e) {
            return null;
        }
    }

    public boolean launchApp(String pkg) {
        if ("__settings__".equals(pkg)) {
            pkg = "com.amazon.tv.settings.v2";
        }
        if ("__original_home__".equals(pkg)) {
            HomeGuardService.pauseGuard(25000);
            Intent home = new Intent(Intent.ACTION_MAIN);
            home.addCategory(Intent.CATEGORY_HOME);
            home.setPackage("com.amazon.tv.launcher");
            home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                context.startActivity(home);
                return true;
            } catch (Exception e) {
                return false;
            }
        }
        PackageManager pm = context.getPackageManager();
        Intent intent = pm.getLeanbackLaunchIntentForPackage(pkg);
        if (intent == null) {
            intent = pm.getLaunchIntentForPackage(pkg);
        }
        if (intent == null) return false;
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            context.startActivity(intent);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String safeLabel(PackageManager pm, ResolveInfo ri) {
        CharSequence cs = ri.loadLabel(pm);
        if (cs != null && cs.length() > 0) return cs.toString().trim();
        return ri.activityInfo.packageName;
    }

    private static String guessCategory(String pkg, String label) {
        String s = (pkg + " " + label).toLowerCase();
        if (s.contains("youtube") || s.contains("hotstar") || s.contains("sony") || s.contains("discovery") || s.contains("prime") || s.contains("movie") || s.contains("ted")) {
            return "Streaming";
        }
        if (s.contains("spotify") || s.contains("music")) return "Music";
        if (s.contains("fancode") || s.contains("formula") || s.contains("soccer") || s.contains("sport")) return "Sports";
        if (s.contains("news") || s.contains("aaj") || s.contains("abp") || s.contains("cnbc") || s.contains("ndtv") || s.contains("india") || s.contains("republic") || s.contains("zee") || s.contains("wion") || s.contains("france24") || s.contains("nhk") || s.contains("haystack") || s.contains("msnbc")) {
            return "News & Live TV";
        }
        return "Apps";
    }

    private static Bitmap drawableToBitmap(Drawable drawable, int maxW, int maxH) {
        if (drawable instanceof BitmapDrawable) {
            Bitmap b = ((BitmapDrawable) drawable).getBitmap();
            if (b != null && b.getWidth() > 0 && b.getHeight() > 0) {
                float scale = Math.min((float) maxW / b.getWidth(), (float) maxH / b.getHeight());
                if (scale < 1f) {
                    return Bitmap.createScaledBitmap(b, Math.max(1, Math.round(b.getWidth() * scale)), Math.max(1, Math.round(b.getHeight() * scale)), true);
                }
                return b;
            }
        }
        int w = Math.max(1, drawable.getIntrinsicWidth() > 0 ? Math.min(drawable.getIntrinsicWidth(), maxW) : maxW);
        int h = Math.max(1, drawable.getIntrinsicHeight() > 0 ? Math.min(drawable.getIntrinsicHeight(), maxH) : maxH);
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        drawable.setBounds(0, 0, canvas.getWidth(), canvas.getHeight());
        drawable.draw(canvas);
        return bmp;
    }
}
