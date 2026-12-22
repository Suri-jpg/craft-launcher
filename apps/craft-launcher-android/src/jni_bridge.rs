//! JNI bridge between `CraftLauncherActivity` (Java) and the Rust Android tablet shell.

#![allow(unsafe_code)]

use std::sync::{Mutex, OnceLock};

use artcraft_launcher_core::protocol::{Event, JobPhase};
use jni::JNIEnv;
use jni::JavaVM;
use jni::objects::{GlobalRef, JClass, JObject, JString, JValue};
use jni::sys::{jboolean, jint, jlong};
use winit::platform::android::activity::AndroidApp;

use crate::backend::{HttpCached, InstalledPkg};
use crate::shell;

struct ActivityHandle {
    vm: JavaVM,
    activity: GlobalRef,
}

static ACTIVITY: OnceLock<Mutex<Option<ActivityHandle>>> = OnceLock::new();

fn activity_slot() -> &'static Mutex<Option<ActivityHandle>> {
    ACTIVITY.get_or_init(|| Mutex::new(None))
}

fn with_activity<R>(f: impl FnOnce(&mut JNIEnv<'_>, &JObject<'_>) -> Result<R, String>) -> Result<R, String> {
    let guard = activity_slot().lock().unwrap_or_else(|e| e.into_inner());
    let handle = guard.as_ref().ok_or_else(|| "CraftLauncherActivity not registered".to_string())?;
    let mut env = handle.vm.attach_current_thread().map_err(|e| e.to_string())?;
    f(&mut env, handle.activity.as_obj())
}

fn call_string_noarg(method: &str) -> Option<String> {
    with_activity(|env, act| {
        let val = env.call_method(act, method, "()Ljava/lang/String;", &[]).map_err(|e| e.to_string())?.l().map_err(|e| e.to_string())?;
        if val.is_null() {
            return Ok(None);
        }
        let s: String = env.get_string(&JString::from(val)).map_err(|e| e.to_string())?.into();
        Ok(Some(s))
    })
    .ok()
    .flatten()
}

pub fn get_files_dir() -> Option<String> {
    call_string_noarg("getFilesDirPath")
}

pub fn get_device_locale() -> Option<String> {
    call_string_noarg("getDeviceLocale")
}

pub fn query_installed(package_name: &str) -> Option<InstalledPkg> {
    with_activity(|env, act| {
        let pkg = env.new_string(package_name).map_err(|e| e.to_string())?;
        let obj = JObject::from(pkg);
        let val = env
            .call_method(act, "queryInstalledPackage", "(Ljava/lang/String;)Ljava/lang/String;", &[JValue::Object(&obj)])
            .map_err(|e| e.to_string())?
            .l()
            .map_err(|e| e.to_string())?;
        if val.is_null() {
            return Ok(None);
        }
        let s: String = env.get_string(&JString::from(val)).map_err(|e| e.to_string())?.into();
        let Some((ver_name, ver_code_str)) = s.split_once('|') else {
            return Ok(None);
        };
        let version_code = ver_code_str.parse::<i64>().unwrap_or(0);
        Ok(Some(InstalledPkg { version_name: ver_name.to_string(), version_code }))
    })
    .ok()
    .flatten()
}

pub fn self_version() -> Option<InstalledPkg> {
    query_installed("ai.storyteller.craftlauncher.tablet")
}

pub fn http_get_cached(url: &str, etag: Option<&str>) -> Result<HttpCached, String> {
    with_activity(|env, act| {
        let u = env.new_string(url).map_err(|e| e.to_string())?;
        let e = env.new_string(etag.unwrap_or("")).map_err(|e| e.to_string())?;
        let (uo, eo) = (JObject::from(u), JObject::from(e));
        let val = env
            .call_method(
                act,
                "httpGetCached",
                "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
                &[JValue::Object(&uo), JValue::Object(&eo)],
            )
            .map_err(|err| err.to_string())?
            .l()
            .map_err(|err| err.to_string())?;
        if val.is_null() {
            return Err("Falha de rede ao consultar GitHub.".into());
        }
        let s: String = env.get_string(&JString::from(val)).map_err(|err| err.to_string())?.into();
        if let Some(err) = s.strip_prefix("ERR:") {
            return Err(err.to_string());
        }
        if s == "304" {
            return Ok(HttpCached::NotModified);
        }
        if let Some(rest) = s.strip_prefix("200|")
            && let Some((resp_etag, body)) = rest.split_once('\n')
        {
            let tag = (!resp_etag.trim().is_empty()).then(|| resp_etag.trim().to_string());
            return Ok(HttpCached::Ok { etag: tag, body: body.to_string() });
        }
        Ok(HttpCached::Ok { etag: None, body: s })
    })
}

pub fn start_download_only(app_id: &str, url: &str, file_name: &str, package_name: &str, is_downgrade: bool) {
    let _ = with_activity(|env, act| {
        let a = env.new_string(app_id).map_err(|e| e.to_string())?;
        let u = env.new_string(url).map_err(|e| e.to_string())?;
        let f = env.new_string(file_name).map_err(|e| e.to_string())?;
        let p = env.new_string(package_name).map_err(|e| e.to_string())?;
        let (ao, uo, fo, po) = (JObject::from(a), JObject::from(u), JObject::from(f), JObject::from(p));
        env.call_method(
            act,
            "startDownloadOnly",
            "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Z)V",
            &[JValue::Object(&ao), JValue::Object(&uo), JValue::Object(&fo), JValue::Object(&po), JValue::Bool(jboolean::from(is_downgrade))],
        )
        .map_err(|e| e.to_string())?;
        Ok(())
    });
}

pub fn has_downloaded_apk(app_id: &str, file_name: &str) -> bool {
    with_activity(|env, act| {
        let a = env.new_string(app_id).map_err(|e| e.to_string())?;
        let f = env.new_string(file_name).map_err(|e| e.to_string())?;
        let (ao, fo) = (JObject::from(a), JObject::from(f));
        let ok = env
            .call_method(act, "hasDownloadedApk", "(Ljava/lang/String;Ljava/lang/String;)Z", &[JValue::Object(&ao), JValue::Object(&fo)])
            .map_err(|e| e.to_string())?
            .z()
            .map_err(|e| e.to_string())?;
        Ok(ok)
    })
    .unwrap_or(false)
}

pub fn install_downloaded_apk(app_id: &str, file_name: &str, package_name: &str, is_downgrade: bool) -> bool {
    with_activity(|env, act| {
        let a = env.new_string(app_id).map_err(|e| e.to_string())?;
        let f = env.new_string(file_name).map_err(|e| e.to_string())?;
        let p = env.new_string(package_name).map_err(|e| e.to_string())?;
        let (ao, fo, po) = (JObject::from(a), JObject::from(f), JObject::from(p));
        let ok = env
            .call_method(
                act,
                "installDownloadedApk",
                "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Z)Z",
                &[JValue::Object(&ao), JValue::Object(&fo), JValue::Object(&po), JValue::Bool(jboolean::from(is_downgrade))],
            )
            .map_err(|e| e.to_string())?
            .z()
            .map_err(|e| e.to_string())?;
        Ok(ok)
    })
    .unwrap_or(false)
}

pub fn cancel_download(app_id: &str) {
    let _ = with_activity(|env, act| {
        let a = env.new_string(app_id).map_err(|e| e.to_string())?;
        let ao = JObject::from(a);
        env.call_method(act, "cancelDownload", "(Ljava/lang/String;)V", &[JValue::Object(&ao)]).map_err(|e| e.to_string())?;
        Ok(())
    });
}

pub fn launch_package(package_name: &str) -> Result<(), String> {
    with_activity(|env, act| {
        let p = env.new_string(package_name).map_err(|e| e.to_string())?;
        let po = JObject::from(p);
        let ok = env
            .call_method(act, "launchPackage", "(Ljava/lang/String;)Z", &[JValue::Object(&po)])
            .map_err(|e| e.to_string())?
            .z()
            .map_err(|e| e.to_string())?;
        if ok { Ok(()) } else { Err("Não foi possível abrir o aplicativo instalado.".into()) }
    })
}

pub fn uninstall_package(package_name: &str) -> Result<(), String> {
    with_activity(|env, act| {
        let p = env.new_string(package_name).map_err(|e| e.to_string())?;
        let po = JObject::from(p);
        env.call_method(act, "uninstallPackage", "(Ljava/lang/String;)V", &[JValue::Object(&po)]).map_err(|e| e.to_string())?;
        Ok(())
    })
}

pub fn storage_info() -> Option<(String, u64, u64, u64)> {
    let raw = call_string_noarg("getStorageInfo")?;
    let mut parts = raw.splitn(4, '|');
    let folder = parts.next()?.to_string();
    let cache = parts.next()?.parse::<u64>().ok()?;
    let free = parts.next()?.parse::<u64>().ok()?;
    let total = parts.next()?.parse::<u64>().ok()?;
    Some((folder, cache, free, total))
}

pub fn clear_download_cache() -> Result<(), String> {
    with_activity(|env, act| {
        env.call_method(act, "clearDownloadCache", "()V", &[]).map_err(|e| e.to_string())?;
        Ok(())
    })
}

pub fn show_notification(title: &str, body: &str) {
    let _ = with_activity(|env, act| {
        let t = env.new_string(title).map_err(|e| e.to_string())?;
        let b = env.new_string(body).map_err(|e| e.to_string())?;
        let (to, bo) = (JObject::from(t), JObject::from(b));
        env.call_method(act, "showNotification", "(Ljava/lang/String;Ljava/lang/String;)V", &[JValue::Object(&to), JValue::Object(&bo)])
            .map_err(|e| e.to_string())?;
        Ok(())
    });
}

pub fn open_shared_fonts_picker() {
    let _ = with_activity(|env, act| {
        env.call_method(act, "openSharedFontsPicker", "()V", &[]).map_err(|e| e.to_string())?;
        Ok(())
    });
}

pub fn open_install_fonts_picker() {
    let _ = with_activity(|env, act| {
        env.call_method(act, "openInstallFontsPicker", "()V", &[]).map_err(|e| e.to_string())?;
        Ok(())
    });
}

pub fn sync_fonts_to_shared_folder() {
    let _ = with_activity(|env, act| {
        env.call_method(act, "syncFontsToSharedFolder", "()V", &[]).map_err(|e| e.to_string())?;
        Ok(())
    });
}

pub fn list_craft_links() -> String {
    call_string_noarg("listCraftLinksJson").unwrap_or_else(|| "[]".into())
}

pub fn list_live_peers() -> String {
    call_string_noarg("listLivePeersJson").unwrap_or_else(|| "[]".into())
}

pub fn delete_craft_link(link_id: &str) {
    let _ = with_activity(|env, act| {
        let id = env.new_string(link_id).map_err(|e| e.to_string())?;
        let obj = JObject::from(id);
        env.call_method(act, "deleteCraftLink", "(Ljava/lang/String;)Z", &[JValue::Object(&obj)]).map_err(|e| e.to_string())?;
        Ok(())
    });
}

pub fn shared_fonts_served_count() -> usize {
    with_activity(|env, act| {
        let n = env.call_method(act, "getServedFontsCount", "()I", &[]).map_err(|e| e.to_string())?.i().map_err(|e| e.to_string())?;
        Ok(n.max(0) as usize)
    })
    .unwrap_or(0)
}

pub fn set_soft_keyboard_visible(visible: bool) {
    let _ = with_activity(|env, act| {
        env.call_method(act, "setSoftKeyboardVisible", "(Z)V", &[JValue::Bool(jboolean::from(visible))]).map_err(|e| e.to_string())?;
        Ok(())
    });
}

pub fn open_url(url: &str) {
    let _ = with_activity(|env, act| {
        let u = env.new_string(url).map_err(|e| e.to_string())?;
        let uo = JObject::from(u);
        env.call_method(act, "openExternalUrl", "(Ljava/lang/String;)V", &[JValue::Object(&uo)]).map_err(|e| e.to_string())?;
        Ok(())
    });
}

// SAFETY: `android_activity` looks up the unmangled `android_main` symbol from `libcraft_launcher_android.so`.
#[unsafe(no_mangle)]
pub fn android_main(app: AndroidApp) {
    android_logger::init_once(android_logger::Config::default().with_max_level(log::LevelFilter::Info).with_tag("CraftLauncher"));
    if let Err(err) = shell::run_android(app) {
        log::error!("CraftLauncher Android failed: {err}");
    }
}

// SAFETY: Called by `CraftLauncherActivity` via JNI with a valid activity reference.
#[unsafe(no_mangle)]
pub extern "system" fn Java_ai_storyteller_craftlauncher_CraftLauncherActivity_nativeRegisterActivity(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    activity: JObject<'_>,
) {
    let Ok(vm) = env.get_java_vm() else { return };
    let Ok(global) = env.new_global_ref(activity) else { return };
    *activity_slot().lock().unwrap_or_else(|e| e.into_inner()) = Some(ActivityHandle { vm, activity: global });
}

// SAFETY: Called by `CraftLauncherActivity` via JNI when display cutout insets change.
#[unsafe(no_mangle)]
pub extern "system" fn Java_ai_storyteller_craftlauncher_CraftLauncherActivity_nativeOnSafeAreaInsets(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    left: jint,
    top: jint,
    right: jint,
    bottom: jint,
) {
    shell::hub().set_safe_area_insets([left.max(0) as f32, top.max(0) as f32, right.max(0) as f32, bottom.max(0) as f32]);
}

// SAFETY: Called by `CraftLauncherActivity` via JNI from `onResume` to refresh installed packages.
#[unsafe(no_mangle)]
pub extern "system" fn Java_ai_storyteller_craftlauncher_CraftLauncherActivity_nativeOnResume(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) {
    shell::hub().request_redetect();
}

// SAFETY: Called by `CraftLauncherActivity` via JNI while downloading an APK.
#[unsafe(no_mangle)]
pub extern "system" fn Java_ai_storyteller_craftlauncher_CraftLauncherActivity_nativeOnDownloadProgress(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    app_id: JString<'_>,
    done: jlong,
    total: jlong,
) {
    let Ok(app) = env.get_string(&app_id) else { return };
    shell::hub().push_backend_event(Event::Progress {
        app: String::from(app),
        phase: JobPhase::Downloading { done: done.max(0) as u64, total: total.max(0) as u64 },
    });
}

// SAFETY: Called by `CraftLauncherActivity` via JNI when a background download completes and waits for manual install.
#[unsafe(no_mangle)]
pub extern "system" fn Java_ai_storyteller_craftlauncher_CraftLauncherActivity_nativeOnDownloadReady(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    app_id: JString<'_>,
    label: JString<'_>,
) {
    let Ok(app) = env.get_string(&app_id) else { return };
    let app_str = String::from(app);
    let label_str = env.get_string(&label).map(String::from).unwrap_or_else(|_| app_str.clone());
    shell::hub().mark_download_ready(&app_str, label_str);
}

// SAFETY: Called by `CraftLauncherActivity` via JNI when an APK download transitions to installing.
#[unsafe(no_mangle)]
pub extern "system" fn Java_ai_storyteller_craftlauncher_CraftLauncherActivity_nativeOnInstallPhase(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    app_id: JString<'_>,
) {
    let Ok(app) = env.get_string(&app_id) else { return };
    shell::hub().push_backend_event(Event::Progress { app: String::from(app), phase: JobPhase::Installing });
}

// SAFETY: Called by `CraftLauncherActivity` via JNI when Craft Link records or live peers change.
#[unsafe(no_mangle)]
pub extern "system" fn Java_ai_storyteller_craftlauncher_CraftLauncherActivity_nativeOnLinksChanged(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) {
    shell::hub().mark_links_dirty();
}

// SAFETY: Called by `CraftLauncherActivity` via JNI when download/install completes or fails.
#[unsafe(no_mangle)]
pub extern "system" fn Java_ai_storyteller_craftlauncher_CraftLauncherActivity_nativeOnJobFinished(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    app_id: JString<'_>,
    ok: jboolean,
    message: JString<'_>,
) {
    let Ok(app) = env.get_string(&app_id) else { return };
    let msg = env.get_string(&message).map(String::from).unwrap_or_default();
    let app_str = String::from(app);
    let result = if ok != 0 { Ok(msg) } else { Err(msg) };
    shell::hub().finish_job(&app_str, result);
}
