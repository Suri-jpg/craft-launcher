//! Android `eframe` shell hosting `artcraft_launcher_ui_egui::LauncherUi`.

use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};

use artcraft_launcher_core::protocol::Event;
use artcraft_launcher_ui_egui::{Disk, Host, LauncherUi, RuntimeFolder, Settings, Storage, StorageApp, TitleBar};
use eframe::egui_wgpu::{WgpuConfiguration, WgpuSetup};
use winit::platform::android::activity::{AndroidApp, AndroidAppWaker};

use crate::backend::{AndroidBackend, AndroidBridge, BackendState, HttpCached, InstalledPkg};
use crate::jni_bridge;

pub struct ShellHub {
    ctx: Mutex<Option<egui::Context>>,
    waker: Mutex<Option<AndroidAppWaker>>,
    safe_area_px: Mutex<[f32; 4]>,
    backend_state: Mutex<Option<Arc<Mutex<BackendState>>>>,
    bridge: Mutex<Option<Arc<dyn AndroidBridge>>>,
    redetect_requested: AtomicBool,
    links_dirty: AtomicBool,
}

static HUB: OnceLock<Arc<ShellHub>> = OnceLock::new();

pub fn hub() -> Arc<ShellHub> {
    Arc::clone(HUB.get_or_init(|| {
        Arc::new(ShellHub {
            ctx: Mutex::new(None),
            waker: Mutex::new(None),
            safe_area_px: Mutex::new([0.0; 4]),
            backend_state: Mutex::new(None),
            bridge: Mutex::new(None),
            redetect_requested: AtomicBool::new(false),
            links_dirty: AtomicBool::new(true),
        })
    }))
}

impl ShellHub {
    pub fn set_waker(&self, waker: AndroidAppWaker) {
        *self.waker.lock().unwrap_or_else(|e| e.into_inner()) = Some(waker);
    }

    pub fn wake(&self) {
        if let Some(ctx) = self.ctx.lock().unwrap_or_else(|e| e.into_inner()).as_ref() {
            ctx.request_repaint();
        }
        if let Some(waker) = self.waker.lock().unwrap_or_else(|e| e.into_inner()).as_ref() {
            waker.wake();
        }
    }

    pub fn set_safe_area_insets(&self, insets_px: [f32; 4]) {
        *self.safe_area_px.lock().unwrap_or_else(|e| e.into_inner()) = insets_px;
        self.wake();
    }

    pub fn request_redetect(&self) {
        self.redetect_requested.store(true, Ordering::Relaxed);
        self.wake();
    }

    pub fn take_redetect(&self) -> bool {
        self.redetect_requested.swap(false, Ordering::Relaxed)
    }

    pub fn mark_links_dirty(&self) {
        self.links_dirty.store(true, Ordering::Relaxed);
        self.wake();
    }

    pub fn take_links_dirty(&self) -> bool {
        self.links_dirty.swap(false, Ordering::Relaxed)
    }

    pub fn push_backend_event(&self, ev: Event) {
        if let Some(st) = self.backend_state.lock().unwrap_or_else(|e| e.into_inner()).as_ref() {
            st.lock().unwrap_or_else(|e| e.into_inner()).events.push(ev);
        }
        self.wake();
    }

    pub fn mark_download_ready(&self, app: &str, label: String) {
        let msg = format!("{label} baixado! Toque em Instalar para instalar no tablet.");
        let next_app = if let Some(st) = self.backend_state.lock().unwrap_or_else(|e| e.into_inner()).as_ref() {
            let mut guard = st.lock().unwrap_or_else(|e| e.into_inner());
            guard.active_jobs.remove(app);
            guard.events.push(Event::ReadyToInstall { app: app.to_string(), ready: true });
            guard.events.push(Event::JobFinished { app: app.to_string(), result: Ok(msg) });
            if guard.active_jobs.is_empty() && !guard.install_queue.is_empty() {
                Some(guard.install_queue.remove(0))
            } else {
                None
            }
        } else {
            None
        };
        if let Some(next) = next_app
            && let Some(st) = self.backend_state.lock().unwrap_or_else(|e| e.into_inner()).as_ref()
            && let Some(br) = self.bridge.lock().unwrap_or_else(|e| e.into_inner()).as_ref()
        {
            AndroidBackend::start_install_for(st, br, next, None);
        }
        self.wake();
    }

    pub fn finish_job(&self, app: &str, result: Result<String, String>) {
        let succeeded = result.is_ok();
        let next_app = if let Some(st) = self.backend_state.lock().unwrap_or_else(|e| e.into_inner()).as_ref() {
            let mut guard = st.lock().unwrap_or_else(|e| e.into_inner());
            guard.active_jobs.remove(app);
            if succeeded {
                guard.events.push(Event::ReadyToInstall { app: app.to_string(), ready: false });
            }
            guard.events.push(Event::JobFinished { app: app.to_string(), result });
            if guard.active_jobs.is_empty() && !guard.install_queue.is_empty() {
                Some(guard.install_queue.remove(0))
            } else {
                None
            }
        } else {
            None
        };
        if let Some(next) = next_app
            && let Some(st) = self.backend_state.lock().unwrap_or_else(|e| e.into_inner()).as_ref()
            && let Some(br) = self.bridge.lock().unwrap_or_else(|e| e.into_inner()).as_ref()
        {
            AndroidBackend::start_install_for(st, br, next, None);
        }
        self.request_redetect();
    }
}

struct JniBridgeImpl {
    hub: Arc<ShellHub>,
}

impl AndroidBridge for JniBridgeImpl {
    fn query_installed(&self, package_name: &str) -> Option<InstalledPkg> {
        jni_bridge::query_installed(package_name)
    }

    fn self_version(&self) -> Option<InstalledPkg> {
        jni_bridge::self_version()
    }

    fn get_files_dir(&self) -> Option<String> {
        jni_bridge::get_files_dir()
    }

    fn get_locale(&self) -> Option<String> {
        jni_bridge::get_device_locale()
    }

    fn http_get_cached(&self, url: &str, etag: Option<&str>) -> Result<HttpCached, String> {
        jni_bridge::http_get_cached(url, etag)
    }

    fn start_download_only(&self, app_id: &str, url: &str, file_name: &str, package_name: &str, is_downgrade: bool) {
        jni_bridge::start_download_only(app_id, url, file_name, package_name, is_downgrade);
    }

    fn has_downloaded_apk(&self, app_id: &str, file_name: &str) -> bool {
        jni_bridge::has_downloaded_apk(app_id, file_name)
    }

    fn install_downloaded_apk(&self, app_id: &str, file_name: &str, package_name: &str, is_downgrade: bool) -> bool {
        jni_bridge::install_downloaded_apk(app_id, file_name, package_name, is_downgrade)
    }

    fn cancel_download(&self, app_id: &str) {
        jni_bridge::cancel_download(app_id);
    }

    fn launch_package(&self, package_name: &str) -> Result<(), String> {
        jni_bridge::launch_package(package_name)
    }

    fn uninstall_package(&self, package_name: &str) -> Result<(), String> {
        jni_bridge::uninstall_package(package_name)
    }

    fn storage_info(&self) -> Option<(String, u64, u64, u64)> {
        jni_bridge::storage_info()
    }

    fn clear_download_cache(&self) -> Result<(), String> {
        jni_bridge::clear_download_cache()
    }

    fn notify(&self, title: &str, body: &str) {
        jni_bridge::show_notification(title, body);
    }

    fn open_shared_fonts_picker(&self) {
        jni_bridge::open_shared_fonts_picker();
    }

    fn sync_fonts_to_shared_folder(&self) {
        jni_bridge::sync_fonts_to_shared_folder();
    }

    fn wake(&self) {
        self.hub.wake();
    }
}

#[derive(Default)]
struct AndroidHost {
    cached_storage: Option<(Storage, Instant)>,
}

impl Host for AndroidHost {
    fn title_bar(&self) -> TitleBar {
        TitleBar::Native
    }

    fn notify(&mut self, title: &str, body: &str) {
        jni_bridge::show_notification(title, body);
    }

    fn open_runtime_folder(&mut self, _folder: RuntimeFolder) -> Result<(), String> {
        jni_bridge::open_shared_fonts_picker();
        Ok(())
    }

    fn storage(&mut self, _apps: &[StorageApp], _apps_folder: Option<&str>) -> Option<Storage> {
        if let Some((ref st, at)) = self.cached_storage
            && at.elapsed() < Duration::from_secs(3)
        {
            return Some(st.clone());
        }
        let (folder, cache_bytes, free, total) = jni_bridge::storage_info()?;
        let st = Storage {
            cache_folder: folder,
            cache_bytes,
            disk: Some(Disk { name: Some("Tablet".into()), free, total }),
            ..Storage::default()
        };
        self.cached_storage = Some((st.clone(), Instant::now()));
        Some(st)
    }

    fn clear_download_cache(&mut self) -> Result<(), String> {
        self.cached_storage = None;
        jni_bridge::clear_download_cache()
    }
}

fn settings_file_path() -> Option<PathBuf> {
    jni_bridge::get_files_dir().map(|d| PathBuf::from(d).join("launcher-settings.json"))
}

fn load_settings(path: Option<&PathBuf>) -> (Settings, String) {
    if let Some(p) = path
        && let Ok(raw) = std::fs::read_to_string(p)
        && let Ok(parsed) = serde_json::from_str::<Settings>(&raw)
    {
        return (parsed, raw);
    }
    let mut settings = Settings::default();
    if let Some(loc) = jni_bridge::get_device_locale()
        && loc.to_ascii_lowercase().starts_with("pt")
    {
        settings.language = "pt-BR".into();
    }
    let raw = serde_json::to_string(&settings).unwrap_or_default();
    (settings, raw)
}

struct AndroidShell {
    ui: LauncherUi,
    host: AndroidHost,
    hub: Arc<ShellHub>,
    ime_open: bool,
    settings_path: Option<PathBuf>,
    last_saved_settings: String,
    last_settings_check: Instant,
    last_font_sync: Instant,
    link_hub: crate::link_hub::LinkHubState,
}

pub fn run_android(android_app: AndroidApp) -> Result<(), String> {
    let hub = hub();
    hub.set_waker(android_app.create_waker());

    let mut wgpu_options = WgpuConfiguration::default();
    if let WgpuSetup::CreateNew(create) = &mut wgpu_options.wgpu_setup {
        create.instance_descriptor.backends = eframe::wgpu::Backends::VULKAN | eframe::wgpu::Backends::GL;
    }
    let options = eframe::NativeOptions { android_app: Some(android_app), wgpu_options, ..Default::default() };

    eframe::run_native(
        "Craft Launcher",
        options,
        Box::new(move |cc| {
            let ctx = &cc.egui_ctx;
            *hub.ctx.lock().unwrap_or_else(|e| e.into_inner()) = Some(ctx.clone());

            let bridge: Arc<dyn AndroidBridge> = Arc::new(JniBridgeImpl { hub: Arc::clone(&hub) });
            *hub.bridge.lock().unwrap_or_else(|e| e.into_inner()) = Some(Arc::clone(&bridge));
            let (backend, state) = AndroidBackend::new(bridge);
            *hub.backend_state.lock().unwrap_or_else(|e| e.into_inner()) = Some(state);

            let settings_path = settings_file_path();
            let (settings, last_saved_settings) = load_settings(settings_path.as_ref());
            let mut ui = LauncherUi::new(ctx, Box::new(backend), settings);
            ui.attach(ctx);

            Ok(Box::new(AndroidShell {
                ui,
                host: AndroidHost::default(),
                hub: Arc::clone(&hub),
                ime_open: false,
                settings_path,
                last_saved_settings,
                last_settings_check: Instant::now(),
                last_font_sync: Instant::now(),
                link_hub: crate::link_hub::LinkHubState::default(),
            }))
        }),
    )
    .map_err(|e| format!("eframe Android error: {e}"))
}

impl eframe::App for AndroidShell {
    fn raw_input_hook(&mut self, ctx: &egui::Context, raw: &mut egui::RawInput) {
        let ppp = ctx.pixels_per_point();
        let scale = if ppp.is_finite() && ppp > 0.0 { ppp } else { 1.0 };
        let [l, t, r, b] = *self.hub.safe_area_px.lock().unwrap_or_else(|e| e.into_inner());
        raw.safe_area_insets = Some(egui::SafeAreaInsets(egui::epaint::MarginF32 {
            left: l / scale,
            top: t / scale,
            right: r / scale,
            bottom: b / scale,
        }));
        self.ui.raw_input(ctx, raw);
    }

    fn logic(&mut self, ctx: &egui::Context, _frame: &mut eframe::Frame) {
        if self.hub.take_redetect() {
            if let Some(st) = self.hub.backend_state.lock().unwrap_or_else(|e| e.into_inner()).as_ref()
                && let Some(br) = self.hub.bridge.lock().unwrap_or_else(|e| e.into_inner()).as_ref()
            {
                AndroidBackend::run_detect_with(st, br);
            }
            jni_bridge::sync_fonts_to_shared_folder();
        }
        self.ui.logic(ctx, &mut self.host);

        if self.last_settings_check.elapsed() >= Duration::from_secs(1) {
            self.last_settings_check = Instant::now();
            if let Some(ref path) = self.settings_path
                && let Ok(encoded) = serde_json::to_string(&self.ui.settings)
                && encoded != self.last_saved_settings
                && std::fs::write(path, &encoded).is_ok()
            {
                self.last_saved_settings = encoded;
            }
        }
        if self.last_font_sync.elapsed() >= Duration::from_secs(12) {
            self.last_font_sync = Instant::now();
            jni_bridge::sync_fonts_to_shared_folder();
        }
    }

    fn ui(&mut self, ui: &mut egui::Ui, _frame: &mut eframe::Frame) {
        ui.ctx().all_styles_mut(|s| {
            s.interaction.selectable_labels = false;
            s.spacing.interact_size.y = s.spacing.interact_size.y.max(30.0);
            s.spacing.scroll.bar_width = 12.0;
            s.spacing.scroll.floating_width = 10.0;
        });
        if self.hub.take_links_dirty() {
            self.link_hub.mark_dirty();
        }
        self.ui.ui(ui, &mut self.host);
        self.link_hub.show(ui.ctx());

        let (wants_ime, open_url) = ui.ctx().output(|o| {
            let url = o.commands.iter().find_map(|c| match c {
                egui::OutputCommand::OpenUrl(u) => Some(u.url.clone()),
                _ => None,
            });
            (o.ime.is_some(), url)
        });
        if let Some(url) = open_url {
            jni_bridge::open_url(&url);
        }
        if wants_ime != self.ime_open {
            self.ime_open = wants_ime;
            jni_bridge::set_soft_keyboard_visible(wants_ime);
        }
    }
}
