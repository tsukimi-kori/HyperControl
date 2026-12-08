package com.cinexaft.hypercontrol.base;

import android.app.Application; import android.content.ContentResolver; import android.content.Context; import android.provider.Settings; import android.text.TextUtils;
import android.util.Log; import com.cinexaft.hypercontrol.base.SettingsHook.Reflect; import com.cinexaft.hypercontrol.hook.systemframework.core.Engine; import com.cinexaft.hypercontrol.hook.systemframework.SafeVolume; import com.cinexaft.hypercontrol.hook.systemframework.PasskeyHooks; import com.cinexaft.hypercontrol.hook.systemframework.FlagSecure;
import com.cinexaft.hypercontrol.hook.security.SecurityHooks; import com.cinexaft.hypercontrol.hook.downloads.DownloadHooks; import com.cinexaft.hypercontrol.hook.html.HtmlHooks; import com.cinexaft.hypercontrol.hook.power.PowerHooks; import com.cinexaft.hypercontrol.hook.systemui.SystemUiHooks; import com.cinexaft.hypercontrol.hook.xms.XmsAuth; import com.cinexaft.hypercontrol.hook.wechat.WechatHooks;
import com.cinexaft.hypercontrol.hook.settings.SettingsHooks; import com.cinexaft.hypercontrol.hook.securitycenter.SecurityCenterHooks;
import io.github.libxposed.api.XposedInterface; import io.github.libxposed.api.XposedModule; import io.github.libxposed.api.XposedModuleInterface;
import java.io.File; import java.lang.reflect.Method; import java.util.Arrays; import java.util.concurrent.CopyOnWriteArraySet; import android.database.ContentObserver; import android.net.Uri; import android.os.Handler; import android.os.Looper; import static com.cinexaft.hypercontrol.base.Entry.Targets.*;

public final class Entry extends XposedModule {
    public static Entry module;
    private static boolean installed, dexKitLoaded;


    // A failure affects only this installation, not the next independent feature.
    private interface Action { void run() throws Throwable; }
    private static boolean attempt(String tag, String message, Action action) {
        try { action.run(); return true; }
        catch (Throwable error) { Log.e(tag, message, error); return false; }
    }
    public static synchronized void loadDexKitLibrary() {
        if (dexKitLoaded) return;
        String directory = module.getModuleApplicationInfo().nativeLibraryDir;
        if (TextUtils.isEmpty(directory)) throw new IllegalStateException("无法获取模块 native library 目录");
        File library = new File(directory, System.mapLibraryName("dexkit"));
        if (!library.isFile()) throw new IllegalStateException("DexKit native library 不存在：" + library.getAbsolutePath());
        System.load(library.getAbsolutePath());
        dexKitLoaded = true;
    }
    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        module = this;
        WechatHooks.onModuleLoaded(param.getProcessName());
    }
    @Override
    public synchronized void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        module = this;
        String pkg = param.getPackageName();
        ClassLoader loader = param.getDefaultClassLoader();
        if (SETTINGS.equals(pkg) && !installed)
            installed = attempt(Hooks.TAG, "Settings hook initialization failed", () -> SettingsHook.install(loader));
        attempt(Hooks.TAG, "App hooks: " + pkg, () -> AppHooks.install(pkg, loader));
    }
    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        module = this;
        WechatHooks.onPackageReady(this, param);
        attempt("HyperControl.Passkey", "Passkey package hooks unavailable", () ->
                PasskeyHooks.packages(this, param.getPackageName(), param.getClassLoader(), param.getApplicationInfo()));
    }
    @Override
    public void onSystemServerStarting(XposedModuleInterface.SystemServerStartingParam param) {
        module = this;
        ClassLoader loader = param.getClassLoader();
        attempt("HyperControl.Passkey", "Passkey system hooks unavailable", () -> PasskeyHooks.server(this, loader));
        Log.i("HyperControl.Core", "ENTRY system_server");
        attempt("HyperControl.Core", "ENTRY core installation aborted", () -> Engine.install(loader));
        attempt(Hooks.TAG, "FlagSecure installation failed", () -> FlagSecure.install(loader));
        attempt("HyperControl.Volume", "ENTRY volume installation aborted", () -> SafeVolume.install(loader));
    }

    public static final class AppHooks {
        private static boolean attachInstalled, featuresAttempted;
        private AppHooks() { }
        public static synchronized void install(String pkg, ClassLoader loader) {
            if (!Targets.isAppPage(pkg) || WECHAT.equals(pkg)) return;
            if (!attachInstalled) attachInstalled = attempt(Hooks.TAG, "Application attach hook: " + pkg, () ->
                Reflect.hook(Application.class.getDeclaredMethod("attach", Context.class), chain -> {
                    Object result = chain.proceed();
                    if (chain.getArg(0) instanceof Context context && pkg.equals(context.getPackageName())) {
                        State.bind(context, pkg);
                        if (XMS.equals(pkg)) {
                            Object host = chain.getThisObject();
                            XmsAuth.install(host instanceof Application app ? app.getClassLoader() : context.getClassLoader());
                        }
                        if (SECURITY.equals(pkg)) {
                            Object host = chain.getThisObject();
                            ClassLoader hostLoader = host instanceof Application app ? app.getClassLoader() : context.getClassLoader();
                            attempt(Hooks.TAG, "Sidebar hook installation failed", () -> SecurityHooks.install(hostLoader));
                            attempt(Hooks.TAG, "Clipboard hook installation failed", () -> SecurityCenterHooks.installClipboard(context, hostLoader));
                        }
                    }
                    return result;
                }));
            if (featuresAttempted) return;
            featuresAttempted = true;
            attempt(Hooks.TAG, "App feature installation: " + pkg, () -> {
                switch (pkg) {
                    case SETTINGS -> SettingsHooks.install(loader);
                    case SECURITY -> SecurityCenterHooks.install(loader);
                    case SYSTEM_UI -> SystemUiHooks.install(loader);
                    case POWER -> PowerHooks.install(loader);
                    case HTML -> HtmlHooks.install(loader);
                    case DOWNLOADS -> DownloadHooks.install(loader);
                    default -> { }
                }
            });
        }
    }
    public static final class Bindings {
        private Bindings() { }
        public static void hook(ClassLoader loader, String owner, String name, Class<?> result,
                                XposedInterface.Hooker hooker, Class<?>... params) {
            hook(loader, owner, name, result, XposedInterface.ExceptionMode.PROTECTIVE, hooker, params);
        }
        public static void hook(ClassLoader loader, String owner, String name, Class<?> result,
                                XposedInterface.ExceptionMode mode, XposedInterface.Hooker hooker, Class<?>... params) {
            Method method = Hooks.bySignature(loader, owner, name, params, result);
            if (method != null) Reflect.attach(method, hooker, mode);
            else Log.w(Hooks.TAG, "signature changed, skipped: " + owner + "#" + name);
        }
        public static XposedInterface.Hooker override(int feature, Object value) {
            return chain -> State.enabled(feature) ? value : chain.proceed();
        }
    }
    public static final class Hooks {
        public static final String TAG = "HyperControl";
        private Hooks() { }
        // Match name and arity only; callers needing overload safety use bySignature.
        public static Method byNameCount(Class<?> owner, String name, int count) {
            if (owner == null) return null;
            for (Method method : owner.getDeclaredMethods()) {
                if (name.equals(method.getName()) && method.getParameterTypes().length == count) {
                    method.setAccessible(true);
                    return method;
                }
            }
            return null;
        }
        public static Method bySignature(ClassLoader loader, String owner, String name, Class<?>[] params, Class<?> result) {
            try {
                Method method = loader.loadClass(owner).getDeclaredMethod(name, params);
                if (method.getReturnType() != result) return null;
                method.setAccessible(true);
                return method;
            } catch (Throwable ignored) { return null; }
        }
        public static boolean install(Method method, XposedInterface.Hooker hooker) { return install(method, hooker, TAG); }
        public static boolean install(Method method, XposedInterface.Hooker hooker, String tag) {
            if (method == null) return false;
            try {
                if (Entry.module != null) Entry.module.deoptimize(method);
                Reflect.hook(method, hooker);
                Log.i(tag, method.toString());
                return true;
            } catch (Throwable error) { Reflect.log(error); return false; }
        }
    }
    public static final class State {
        public static final String MOBILE_TEXT = "hypercontrol_mobile_type_text";
        public static final String ICON_MOBILE_ROW_STYLE = "hypercontrol_icon_mobile_row_style";
        public static final String ICON_CELLULAR_TYPE_ORDER = "hypercontrol_icon_cellular_type_order";
        public static final String ICON_TYPE_SIZE_PERCENT = "hypercontrol_icon_type_size_percent";
        public static final String ICON_TYPE_WEIGHT = "hypercontrol_icon_type_weight";
        public static final String ICON_NON_DEFAULT_SIM_VISIBILITY = "hypercontrol_icon_non_default_sim_visibility";
        public static final String CC_BATTERY_PERCENT_STYLE = "hypercontrol_cc_battery_percent_style";
        public static final String CC_CARRIER_BADGE_ONE = "hypercontrol_cc_carrier_badge_one";
        public static final String CC_CARRIER_BADGE_TWO = "hypercontrol_cc_carrier_badge_two";
        public static final String CC_ICON_ROW_OVERRIDES = "hypercontrol_cc_icon_row_overrides";
        private static final String[] SYSTEM_UI_EXTRA_KEYS = {
            MOBILE_TEXT, ICON_MOBILE_ROW_STYLE, ICON_CELLULAR_TYPE_ORDER,
            ICON_TYPE_SIZE_PERCENT, ICON_TYPE_WEIGHT, ICON_NON_DEFAULT_SIM_VISIBILITY,
            CC_BATTERY_PERCENT_STYLE, CC_CARRIER_BADGE_ONE, CC_CARRIER_BADGE_TWO,
            CC_ICON_ROW_OVERRIDES
        };
        // Stable feature slots; null entries must not be removed or renumbered.
        private static final String[] KEYS = {
            "hide_media_island", null, null, "power_dont_kill", "power_disable_cloud", // 0–4
            "html_disable_cloud", "downloads_remove_xl", "hide_mobile_activity", // 5–7
            "hide_wifi_activity", "hide_wifi_standard", "hide_mobile_type_on_wifi", null, // 8–11
            "swap_mobile_wifi", "xms_auth_unlock", null, null, null, // 12–16
            "wechat_pad", "wechat_auto_select_original", null, // 17–19
            "wechat_disable_typing_status", "wechat_hide_sns_ads", null, // 20–22 (22 retired)
            "security_sidebar_no_recommend", "disable_freeform_fullscreen_drag", // 23–24
            "settings_disable_simplified_colormode", "securitycenter_clipboard_toast", // 25–26
            "securitycenter_more_battery_info", // 27
            "control_center_rounded_square", // 28
            "island_pull_down_stretch", "media_super_island_unlock_whitelist", // 29–30
            "persistent_lockscreen_notifications", // 31
            "icon_cellular_type_single", "icon_cellular_type_small_5ga", // 32–33
            "icon_type_typography", "cc_hide_date", "cc_carrier_two_line", // 34–36
            "cc_carrier_show_badge", "cc_carrier_show_non_data_type" // 37–38 — append only
        };
        private static final class Snapshot {
            final boolean[] flags;
            final String mobileText;
            final int iconMobileRowStyle;
            final int iconCellularTypeOrder;
            final int iconTypeSizePercent;
            final int iconTypeWeight;
            final int iconNonDefaultSimVisibility;
            final int ccBatteryPercentStyle;
            final String ccCarrierBadgeOne;
            final String ccCarrierBadgeTwo;
            final String ccIconRowOverrides;
            Snapshot(boolean[] flags, String mobileText, int iconMobileRowStyle,
                     int iconCellularTypeOrder, int iconTypeSizePercent, int iconTypeWeight,
                     int iconNonDefaultSimVisibility, int ccBatteryPercentStyle,
                     String ccCarrierBadgeOne, String ccCarrierBadgeTwo, String ccIconRowOverrides) {
                this.flags = flags;
                this.mobileText = mobileText;
                this.iconMobileRowStyle = iconMobileRowStyle;
                this.iconCellularTypeOrder = iconCellularTypeOrder;
                this.iconTypeSizePercent = iconTypeSizePercent;
                this.iconTypeWeight = iconTypeWeight;
                this.iconNonDefaultSimVisibility = iconNonDefaultSimVisibility;
                this.ccBatteryPercentStyle = ccBatteryPercentStyle;
                this.ccCarrierBadgeOne = ccCarrierBadgeOne;
                this.ccCarrierBadgeTwo = ccCarrierBadgeTwo;
                this.ccIconRowOverrides = ccIconRowOverrides;
            }
            boolean sameAs(Snapshot other) {
                return Arrays.equals(flags, other.flags)
                    && TextUtils.equals(mobileText, other.mobileText)
                    && iconMobileRowStyle == other.iconMobileRowStyle
                    && iconCellularTypeOrder == other.iconCellularTypeOrder
                    && iconTypeSizePercent == other.iconTypeSizePercent
                    && iconTypeWeight == other.iconTypeWeight
                    && iconNonDefaultSimVisibility == other.iconNonDefaultSimVisibility
                    && ccBatteryPercentStyle == other.ccBatteryPercentStyle
                    && TextUtils.equals(ccCarrierBadgeOne, other.ccCarrierBadgeOne)
                    && TextUtils.equals(ccCarrierBadgeTwo, other.ccCarrierBadgeTwo)
                    && TextUtils.equals(ccIconRowOverrides, other.ccIconRowOverrides);
            }
        }
        private static volatile Snapshot snapshot = new Snapshot(
            new boolean[KEYS.length], null, 0, 0, 100, 400, 0, 0, null, null, null);
        private static final CopyOnWriteArraySet<Runnable> listeners = new CopyOnWriteArraySet<>();
        private static ContentResolver resolver;
        private static ContentObserver observer;
        private static Handler main;
        private static int[] boundFeatures;
        private static String boundPackage;

        public static synchronized void bind(Context context, String pkg) {
            int[] features = switch (pkg) {
                case SETTINGS -> new int[]{25};
                case SYSTEM_UI -> new int[]{0, 7, 8, 9, 10, 12, 24, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38};
                case POWER -> new int[]{3, 4};
                case HTML -> new int[]{5};
                case DOWNLOADS -> new int[]{6};
                case SECURITY -> new int[]{23, 26, 27};
                case XMS -> new int[]{13};
                case WECHAT -> new int[]{17, 18, 20, 21};
                default -> null;
            };
            if (features == null) return;
            if (pkg.equals(boundPackage) && observer != null) { reload(); return; }
            if (resolver != null && observer != null) {
                try { resolver.unregisterContentObserver(observer); }
                catch (Throwable error) { Reflect.log(error); }
            }
            resolver = context.getContentResolver();
            boundFeatures = features;
            boundPackage = pkg;
            main = new Handler(Looper.getMainLooper());
            ContentObserver candidate = new ContentObserver(main) {
                @Override public void onChange(boolean selfChange) { reload(); }
                @Override public void onChange(boolean selfChange, Uri uri) { reload(); }
            };
            observer = null;
            try {
                // Register first, then read: a write racing with attach cannot be lost.
                for (int feature : features) {
                    resolver.registerContentObserver(Settings.Global.getUriFor(setting(KEYS[feature])), false, candidate);
                }
                if (SYSTEM_UI.equals(pkg)) {
                    for (String extra : SYSTEM_UI_EXTRA_KEYS) {
                        resolver.registerContentObserver(Settings.Global.getUriFor(extra), false, candidate);
                    }
                }
                observer = candidate;
                Log.i(Hooks.TAG, "Live settings observing: " + pkg);
            } catch (Throwable error) {
                try { resolver.unregisterContentObserver(candidate); }
                catch (Throwable ignored) { }
                Log.w(Hooks.TAG, "Live settings observer unavailable: " + pkg, error);
            }
            reload();
        }
        private static int readInt(String key, int defaultValue, int previous) {
            try { return Settings.Global.getInt(resolver, key, defaultValue); }
            catch (Throwable error) { Reflect.log(error); return previous; }
        }
        private static String readString(String key, String fallback) {
            try { return Settings.Global.getString(resolver, key); }
            catch (Throwable error) { Reflect.log(error); return fallback; }
        }
        private static synchronized void reload() {
            if (resolver == null || boundFeatures == null) return;
            Snapshot before = snapshot;
            boolean[] loaded = before.flags.clone();
            for (int feature : boundFeatures) {
                loaded[feature] = readInt(setting(KEYS[feature]), 0, loaded[feature] ? 1 : 0) == 1;
            }
            String text = before.mobileText;
            int mobileRowStyle = before.iconMobileRowStyle;
            int cellularTypeOrder = before.iconCellularTypeOrder;
            int typeSizePercent = before.iconTypeSizePercent;
            int typeWeight = before.iconTypeWeight;
            int nonDefaultSim = before.iconNonDefaultSimVisibility;
            int ccBatteryStyle = before.ccBatteryPercentStyle;
            String badgeOne = before.ccCarrierBadgeOne;
            String badgeTwo = before.ccCarrierBadgeTwo;
            String rowOverrides = before.ccIconRowOverrides;
            if (SYSTEM_UI.equals(boundPackage)) {
                text = readString(MOBILE_TEXT, text);
                mobileRowStyle = readInt(ICON_MOBILE_ROW_STYLE, 0, mobileRowStyle);
                cellularTypeOrder = readInt(ICON_CELLULAR_TYPE_ORDER, 0, cellularTypeOrder);
                typeSizePercent = readInt(ICON_TYPE_SIZE_PERCENT, 100, typeSizePercent);
                typeWeight = readInt(ICON_TYPE_WEIGHT, 400, typeWeight);
                nonDefaultSim = readInt(ICON_NON_DEFAULT_SIM_VISIBILITY, 0, nonDefaultSim);
                ccBatteryStyle = readInt(CC_BATTERY_PERCENT_STYLE, 0, ccBatteryStyle);
                badgeOne = readString(CC_CARRIER_BADGE_ONE, badgeOne);
                badgeTwo = readString(CC_CARRIER_BADGE_TWO, badgeTwo);
                rowOverrides = readString(CC_ICON_ROW_OVERRIDES, rowOverrides);
            }
            Snapshot next = new Snapshot(loaded, text, mobileRowStyle, cellularTypeOrder,
                typeSizePercent, typeWeight, nonDefaultSim, ccBatteryStyle,
                badgeOne, badgeTwo, rowOverrides);
            if (before.sameAs(next)) return;
            snapshot = next;
            StringBuilder changed = new StringBuilder();
            for (int feature : boundFeatures) {
                if (before.flags[feature] != loaded[feature]) {
                    if (changed.length() > 0) changed.append(',');
                    changed.append(feature).append('=').append(loaded[feature] ? 1 : 0);
                }
            }
            if (!TextUtils.equals(before.mobileText, text)) changed.append(" text");
            if (before.iconMobileRowStyle != mobileRowStyle
                || before.iconCellularTypeOrder != cellularTypeOrder
                || before.iconTypeSizePercent != typeSizePercent
                || before.iconTypeWeight != typeWeight
                || before.iconNonDefaultSimVisibility != nonDefaultSim
                || before.ccBatteryPercentStyle != ccBatteryStyle
                || !TextUtils.equals(before.ccCarrierBadgeOne, badgeOne)
                || !TextUtils.equals(before.ccCarrierBadgeTwo, badgeTwo)
                || !TextUtils.equals(before.ccIconRowOverrides, rowOverrides)) {
                changed.append(" icon");
            }
            Log.i(Hooks.TAG, "Live settings updated: " + boundPackage + " [" + changed + "]");
            main.post(() -> {
                for (Runnable listener : listeners) {
                    try { listener.run(); }
                    catch (Throwable error) { Log.w(Hooks.TAG, "Live refresh failed", error); }
                }
            });
        }
        /** Callbacks run on the host main thread; keep them short and retain no Activity strongly. */
        public static void addListener(Runnable listener) { listeners.add(listener); }
        public static void removeListener(Runnable listener) { listeners.remove(listener); }
        public static String customMobileText() {
            String text = snapshot.mobileText;
            return TextUtils.isEmpty(text) ? null : text;
        }
        public static int iconMobileRowStyle() { return snapshot.iconMobileRowStyle; }
        public static int iconCellularTypeOrder() { return snapshot.iconCellularTypeOrder; }
        public static int iconTypeSizePercent() { return snapshot.iconTypeSizePercent; }
        public static int iconTypeWeight() { return snapshot.iconTypeWeight; }
        public static int iconNonDefaultSimVisibility() { return snapshot.iconNonDefaultSimVisibility; }
        public static int ccBatteryPercentStyle() { return snapshot.ccBatteryPercentStyle; }
        public static String ccCarrierBadgeOne() { return snapshot.ccCarrierBadgeOne; }
        public static String ccCarrierBadgeTwo() { return snapshot.ccCarrierBadgeTwo; }
        public static String ccIconRowOverrides() { return snapshot.ccIconRowOverrides; }
        public static boolean enabled(int index) {
            return index >= 0 && index < KEYS.length && snapshot.flags[index];
        }
        public static String key(int index) {
            String key = KEYS[index];
            if (key == null) throw new IllegalArgumentException("No setting for slot " + index);
            return key;
        }
        public static String setting(String name) { return "hypercontrol_".concat(name); }
        public static int signalMask() {
            boolean[] current = snapshot.flags;
            return (current[7] ? 1 : 0) | (current[8] ? 2 : 0) | (current[9] ? 4 : 0);
        }
    }
    public static final class Keys {
        private static final String[] names = "downgrade|bypass_digest|bypass_exact_sig_match|bypass_shared_user|bypass_verification|use_previous_signatures|disable_verification_agent|bypass_block|allow_hidden_apis_for_system_apps|bypass_resource_arsc_restrictions".split("\\|");
        public static String key(int index) { return "system_framework_n_".concat(name(index)); }
        public static String name(int index) { return names[index]; }
    }
    public static final class Targets {
        public static final String FRAMEWORK = "android";
        public static final String SETTINGS = "com.android.settings";
        public static final String SYSTEM_UI = "com.android.systemui";
        public static final String POWER = "com.miui.powerkeeper";
        public static final String HTML = "com.android.htmlviewer";
        public static final String DOWNLOADS = "com.android.providers.downloads";
        public static final String SECURITY = "com.miui.securitycenter";
        public static final String XMS = "com.xiaomi.xmsf";
        public static final String WECHAT = "com.tencent.mm";
        static boolean isAppPage(String target) {
            return target != null && switch (target) {
                case SETTINGS, SYSTEM_UI, POWER, HTML, DOWNLOADS, SECURITY, XMS, WECHAT -> true;
                default -> false;
            };
        }
        static boolean canRestart(String target) { return FRAMEWORK.equals(target) || isAppPage(target); }
        private Targets() { }
    }
}
