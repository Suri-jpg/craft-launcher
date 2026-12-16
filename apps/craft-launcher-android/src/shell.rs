//! Android `eframe` shell hosting `artcraft_launcher_ui_egui::LauncherUi`.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

use artcraft_launcher_core::protocol::Event;
use artcraft_launcher_ui_egui::{Host, LauncherUi, Settings, TitleBar};
use eframe::egui_wgpu::{WgpuConfiguration, WgpuSetup};
use winit::platform::android::activity::{AndroidApp, AndroidAppWaker};

use crate::backend::{AndroidBackend, AndroidBridge, BackendState, InstalledPkg};
use crate::jni_bridge;

pub struct ShellHub {
    ctx: Mutex<Option<egui::Context>>,
    waker: Mutex<Option<AndroidAppWaker>>,
    safe_area_px: Mutex<[f32; 4]>,
    backend_state: Mutex<Option<Arc<Mutex<BackendState>>>>,
    redetect_requested: AtomicBool,
}

static HUB: OnceLock<Arc<ShellHub>> = OnceLock::new();

pub fn hub() -> Arc<ShellHub> {
    Arc::clone(HUB.get_or_init(|| {
        Arc::new(ShellHub {
            ctx: Mutex::new(None),
            waker: Mutex::new(None),
            safe_area_px: Mutex::new([0.0; 4]),
            backend_state: Mutex::new(None),
            redetect_requested: AtomicBool::new(false),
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

    pub fn push_backend_event(&self, ev: Event) {
        if let Some(st) = self.backend_state.lock().unwrap_or_else(|e| e.into_inner()).as_ref() {
            st.lock().unwrap_or_else(|e| e.into_inner()).events.push(ev);
        }
        self.wake();
    }

    pub fn finish_job(&self, app: &str, result: Result<String, String>) {
        if let Some(st) = self.backend_state.lock().unwrap_or_else(|e| e.into_inner()).as_ref() {
            let mut guard = st.lock().unwrap_or_else(|e| e.into_inner());
            guard.active_jobs.remove(app);
            guard.events.push(Event::JobFinished { app: app.to_string(), result });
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

    fn http_get(&self, url: &str) -> Result<String, String> {
        jni_bridge::http_get(url)
    }

    fn start_download_and_install(&self, app_id: &str, url: &str, file_name: &str, package_name: &str, is_downgrade: bool) {
        jni_bridge::start_download_and_install(app_id, url, file_name, package_name, is_downgrade);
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

    fn wake(&self) {
        self.hub.wake();
    }
}

#[derive(Default)]
struct AndroidHost;

impl Host for AndroidHost {
    fn title_bar(&self) -> TitleBar {
        TitleBar::Native
    }
}

struct AndroidShell {
    ui: LauncherUi,
    host: AndroidHost,
    hub: Arc<ShellHub>,
    ime_open: bool,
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
            let (backend, state) = AndroidBackend::new(bridge);
            *hub.backend_state.lock().unwrap_or_else(|e| e.into_inner()) = Some(state);

            let settings = Settings::default();
            let mut ui = LauncherUi::new(ctx, Box::new(backend), settings);
            ui.attach(ctx);

            Ok(Box::new(AndroidShell { ui, host: AndroidHost, hub: Arc::clone(&hub), ime_open: false }))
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
            self.ui.check_now();
        }
        self.ui.logic(ctx, &mut self.host);
    }

    fn ui(&mut self, ui: &mut egui::Ui, _frame: &mut eframe::Frame) {
        ui.ctx().all_styles_mut(|s| {
            s.interaction.selectable_labels = false;
            s.spacing.interact_size.y = s.spacing.interact_size.y.max(30.0);
            s.spacing.scroll.bar_width = 12.0;
            s.spacing.scroll.floating_width = 10.0;
        });
        self.ui.ui(ui, &mut self.host);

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
