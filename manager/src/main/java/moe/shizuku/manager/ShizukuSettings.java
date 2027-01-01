package moe.shizuku.manager;

import android.app.ActivityThread;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.os.Build;

import androidx.annotation.IntDef;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatDelegate;

import java.lang.annotation.Retention;
import java.util.Locale;

import moe.shizuku.manager.utils.EmptySharedPreferencesImpl;
import moe.shizuku.manager.utils.EnvironmentUtils;

import static java.lang.annotation.RetentionPolicy.SOURCE;

public class ShizukuSettings {

    public static final String NAME = "settings";
    public static final String NIGHT_MODE = "night_mode";
    public static final String KEEP_START_ON_BOOT = "start_on_boot";

    // State that only makes sense on this phone. Not listed in the backup rules, so never restored elsewhere.
    private static final String LOCAL_NAME = "local";

    private static SharedPreferences sPreferences;
    private static SharedPreferences sLocalPreferences;

    public static SharedPreferences getPreferences() {
        return sPreferences;
    }

    public static SharedPreferences getLocalPreferences() {
        return sLocalPreferences;
    }

    @NonNull
    private static Context getSettingsStorageContext(@NonNull Context context) {
        Context storageContext;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            storageContext = context.createDeviceProtectedStorageContext();
        } else {
            storageContext = context;
        }

        storageContext = new ContextWrapper(storageContext) {
            @Override
            public SharedPreferences getSharedPreferences(String name, int mode) {
                try {
                    return super.getSharedPreferences(name, mode);
                } catch (IllegalStateException e) {
                    // SharedPreferences in credential encrypted storage are not available until after user is unlocked
                    return new EmptySharedPreferencesImpl();
                }
            }
        };

        return storageContext;
    }

    public static void initialize(Context context) {
        if (sPreferences == null) {
            Context storageContext = getSettingsStorageContext(context);
            sPreferences = storageContext.getSharedPreferences(NAME, Context.MODE_PRIVATE);
            sLocalPreferences = storageContext.getSharedPreferences(LOCAL_NAME, Context.MODE_PRIVATE);
            removeMovedKeys();
        }
    }

    /**
     * Earlier builds kept these in the backed up preferences. They are dropped rather than
     * moved: that trusted list could contain networks the user never approved, and the rest
     * is worked out again the next time the server starts.
     */
    private static void removeMovedKeys() {
        String[] keys = {
                "huawei_wireless_adb_trusted_networks",
                "huawei_wireless_adb_paired",
                "huawei_wireless_adb_last_status",
                "wireless_adb_last_port",
        };
        SharedPreferences.Editor editor = null;
        for (String key : keys) {
            if (!sPreferences.contains(key)) continue;
            if (editor == null) editor = sPreferences.edit();
            editor.remove(key);
        }
        if (editor != null) editor.apply();
    }

    @IntDef({
            LaunchMethod.UNKNOWN,
            LaunchMethod.ROOT,
            LaunchMethod.ADB,
    })
    @Retention(SOURCE)
    public @interface LaunchMethod {
        int UNKNOWN = -1;
        int ROOT = 0;
        int ADB = 1;
    }

    @LaunchMethod
    public static int getLastLaunchMode() {
        return getPreferences().getInt("mode", LaunchMethod.UNKNOWN);
    }

    public static void setLastLaunchMode(@LaunchMethod int method) {
        getPreferences().edit().putInt("mode", method).apply();
    }

    @AppCompatDelegate.NightMode
    public static int getNightMode() {
        int defValue = AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM;
        if (EnvironmentUtils.isWatch(ActivityThread.currentActivityThread().getApplication())) {
            defValue = AppCompatDelegate.MODE_NIGHT_YES;
        }
        return getPreferences().getInt(NIGHT_MODE, defValue);
    }

    public static Locale getLocale() {
        return Locale.ENGLISH;
    }
}
