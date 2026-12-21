//! Android native backend for ArtCraft Launcher (`artcraft_launcher_core::protocol::Backend`).
//!
//! Fetches GitHub Releases with on-disk `ETag` + JSON caching for the 4 Android tablet forks
//! (`Suri-jpg/{effectcraft,filmcraft,vectorcraft,photocraft}`) plus `Suri-jpg/craft-launcher`,
//! detects installed APKs via Android's `PackageManager`, streams downloads with live progress,
//! and installs APKs via `PackageInstaller.Session` with automatic downgrade guidance and
//! multi-app update queuing.

use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::{SystemTime, UNIX_EPOCH};

use artcraft_launcher_core::platform::{Arch, Os, PackageKind, Platform};
use artcraft_launcher_core::protocol::{Backend, Capabilities, Command, Event, JobPhase, LatestRelease, Origin, Source};
use artcraft_launcher_core::release::{Asset, Release};
use artcraft_launcher_core::status::{InstallSource, Installed};
use artcraft_launcher_core::version;
use serde_json::Value;

pub const LAUNCHER_REPO: &str = "Suri-jpg/craft-launcher";
pub const LAUNCHER_ID: &str = "artcraft-launcher";

#[derive(Clone, Copy, Debug)]
pub struct TabletAppSpec {
    pub id: &'static str,
    pub repo: &'static str,
    pub package_name: &'static str,
}

pub const TABLET_APPS: [TabletAppSpec; 4] = [
    TabletAppSpec { id: "effectcraft", repo: "Suri-jpg/effectcraft", package_name: "ai.storyteller.effectcraft.tablet" },
    TabletAppSpec { id: "filmcraft", repo: "Suri-jpg/filmcraft", package_name: "ai.storyteller.filmcraft.tablet" },
    TabletAppSpec { id: "vectorcraft", repo: "Suri-jpg/vectorcraft", package_name: "ai.storyteller.vectorcraft.tablet" },
    TabletAppSpec { id: "photocraft", repo: "Suri-jpg/photocraft", package_name: "ai.storyteller.photocraft.tablet" },
];

pub fn app_spec(id: &str) -> Option<TabletAppSpec> {
    TABLET_APPS.iter().copied().find(|a| a.id == id)
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct InstalledPkg {
    pub version_name: String,
    pub version_code: i64,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum HttpCached {
    NotModified,
    Ok { etag: Option<String>, body: String },
}

/// Platform bridge implemented by JNI on Android and test doubles on host.
pub trait AndroidBridge: Send + Sync + 'static {
    fn query_installed(&self, package_name: &str) -> Option<InstalledPkg>;
    fn self_version(&self) -> Option<InstalledPkg>;
    fn get_files_dir(&self) -> Option<String>;
    fn get_locale(&self) -> Option<String>;
    fn http_get_cached(&self, url: &str, etag: Option<&str>) -> Result<HttpCached, String>;
    fn start_download_only(&self, app_id: &str, url: &str, file_name: &str, package_name: &str, is_downgrade: bool);
    fn has_downloaded_apk(&self, app_id: &str, file_name: &str) -> bool;
    fn install_downloaded_apk(&self, app_id: &str, file_name: &str, package_name: &str, is_downgrade: bool) -> bool;
    fn cancel_download(&self, app_id: &str);
    fn launch_package(&self, package_name: &str) -> Result<(), String>;
    fn uninstall_package(&self, package_name: &str) -> Result<(), String>;
    fn storage_info(&self) -> Option<(String, u64, u64, u64)>;
    fn clear_download_cache(&self) -> Result<(), String>;
    fn notify(&self, title: &str, body: &str);
    fn open_shared_fonts_picker(&self);
    fn sync_fonts_to_shared_folder(&self);
    fn wake(&self);
}

#[derive(Default)]
pub struct BackendState {
    pub events: Vec<Event>,
    pub releases: HashMap<String, Vec<Release>>,
    pub installed: HashMap<String, InstalledPkg>,
    pub launcher_latest: Option<Release>,
    pub active_jobs: HashMap<String, bool>,
    pub install_queue: Vec<String>,
}

pub struct AndroidBackend {
    bridge: Arc<dyn AndroidBridge>,
    state: Arc<Mutex<BackendState>>,
}

impl AndroidBackend {
    pub fn new(bridge: Arc<dyn AndroidBridge>) -> (Self, Arc<Mutex<BackendState>>) {
        let state = Arc::new(Mutex::new(BackendState::default()));
        (Self { bridge, state: Arc::clone(&state) }, state)
    }

    pub fn push_event(state: &Arc<Mutex<BackendState>>, ev: Event, bridge: &Arc<dyn AndroidBridge>) {
        state.lock().unwrap_or_else(|e| e.into_inner()).events.push(ev);
        bridge.wake();
    }

    fn cache_paths(bridge: &Arc<dyn AndroidBridge>, key: &str) -> Option<(PathBuf, PathBuf)> {
        let root = bridge.get_files_dir()?;
        let dir = PathBuf::from(root).join("github_cache");
        let _ = std::fs::create_dir_all(&dir);
        Some((dir.join(format!("{key}.json")), dir.join(format!("{key}.etag"))))
    }

    fn fetch_releases_cached(bridge: &Arc<dyn AndroidBridge>, key: &str, url: &str) -> Result<Vec<Release>, String> {
        let paths = Self::cache_paths(bridge, key);
        let saved_etag = paths.as_ref().and_then(|(_, e)| std::fs::read_to_string(e).ok()).map(|s| s.trim().to_string()).filter(|s| !s.is_empty());
        let cached_json = paths.as_ref().and_then(|(j, _)| std::fs::read_to_string(j).ok()).filter(|s| !s.is_empty());

        match bridge.http_get_cached(url, saved_etag.as_deref()) {
            Ok(HttpCached::NotModified) => {
                if let Some(body) = cached_json {
                    return parse_github_releases(&body);
                }
                match bridge.http_get_cached(url, None)? {
                    HttpCached::Ok { etag, body } => {
                        Self::save_cache(&paths, etag.as_deref(), &body);
                        parse_github_releases(&body)
                    }
                    HttpCached::NotModified => Err("Cache local vazio após 304.".into()),
                }
            }
            Ok(HttpCached::Ok { etag, body }) => {
                let parsed = parse_github_releases(&body)?;
                Self::save_cache(&paths, etag.as_deref(), &body);
                Ok(parsed)
            }
            Err(err) => {
                if let Some(body) = cached_json
                    && let Ok(parsed) = parse_github_releases(&body)
                {
                    return Ok(parsed);
                }
                Err(err)
            }
        }
    }

    fn save_cache(paths: &Option<(PathBuf, PathBuf)>, etag: Option<&str>, body: &str) {
        let Some((json_path, etag_path)) = paths else { return };
        let _ = std::fs::write(json_path, body);
        if let Some(tag) = etag {
            let _ = std::fs::write(etag_path, tag);
        }
    }

    fn has_cached_apk(files_root: Option<&PathBuf>, app_id: &str) -> bool {
        let Some(dir) = files_root.map(|r| r.join("apks").join(app_id)) else {
            return false;
        };
        let Ok(entries) = std::fs::read_dir(dir) else {
            return false;
        };
        entries.flatten().any(|entry| {
            let is_apk = entry
                .path()
                .extension()
                .and_then(|e| e.to_str())
                .is_some_and(|e| e.eq_ignore_ascii_case("apk"));
            is_apk && entry.metadata().is_ok_and(|m| m.is_file() && m.len() > 100 * 1024)
        })
    }

    pub fn run_detect_with(state: &Arc<Mutex<BackendState>>, bridge: &Arc<dyn AndroidBridge>) {
        let bridge = Arc::clone(bridge);
        let state = Arc::clone(state);
        std::thread::spawn(move || {
            let mut batch = Vec::new();
            let mut map = HashMap::new();
            let files_root = bridge.get_files_dir().map(PathBuf::from);
            for spec in TABLET_APPS {
                let info = bridge.query_installed(spec.package_name);
                let installed = info.as_ref().map(|p| Installed {
                    version: version::parse(&p.version_name),
                    source: InstallSource::Launcher,
                    location: spec.package_name.to_string(),
                    package: Some(spec.package_name.to_string()),
                    externally_managed: false,
                    origin: None,
                    installation: None,
                });
                if let Some(p) = info {
                    map.insert(spec.id.to_string(), p);
                }
                if installed.is_some() {
                    batch.push(Event::Installable { app: spec.id.to_string(), installable: true });
                }
                if Self::has_cached_apk(files_root.as_ref(), spec.id) {
                    batch.push(Event::ReadyToInstall { app: spec.id.to_string(), ready: true });
                }
                batch.push(Event::Detected { app: spec.id.to_string(), installed });
            }
            {
                let mut st = state.lock().unwrap_or_else(|e| e.into_inner());
                st.installed = map;
                st.events.extend(batch);
            }
            bridge.wake();
        });
    }

    fn run_detect(&self) {
        Self::run_detect_with(&self.state, &self.bridge);
    }

    fn run_check_updates(&self) {
        let bridge = Arc::clone(&self.bridge);
        let state = Arc::clone(&self.state);
        Self::push_event(&state, Event::CheckStarted, &bridge);
        std::thread::spawn(move || {
            for spec in TABLET_APPS {
                let url = format!("https://api.github.com/repos/{}/releases?per_page=20", spec.repo);
                match Self::fetch_releases_cached(&bridge, spec.id, &url) {
                    Ok(list) => {
                        let ready = list
                            .first()
                            .and_then(|r| r.assets.iter().find(|a| a.name.to_ascii_lowercase().ends_with(".apk")))
                            .is_some_and(|a| bridge.has_downloaded_apk(spec.id, &a.name));
                        let latest = list.first().cloned().map_or(LatestRelease::None, LatestRelease::Found);
                        let mut st = state.lock().unwrap_or_else(|e| e.into_inner());
                        st.releases.insert(spec.id.to_string(), list);
                        if st.installed.contains_key(spec.id) {
                            st.events.push(Event::Installable { app: spec.id.to_string(), installable: true });
                        }
                        st.events.push(Event::ReadyToInstall { app: spec.id.to_string(), ready });
                        st.events.push(Event::Latest { app: spec.id.to_string(), latest, from: Origin::GitHub });
                    }
                    Err(err) => {
                        state.lock().unwrap_or_else(|e| e.into_inner()).events.push(Event::Latest {
                            app: spec.id.to_string(),
                            latest: LatestRelease::Failed(err),
                            from: Origin::GitHub,
                        });
                    }
                }
                bridge.wake();
            }

            let launcher_url = format!("https://api.github.com/repos/{LAUNCHER_REPO}/releases?per_page=5");
            if let Ok(list) = Self::fetch_releases_cached(&bridge, "launcher", &launcher_url)
                && let Some(latest) = list.first().cloned()
            {
                let cur_pkg = bridge.self_version();
                let cur_ver = cur_pkg.as_ref().and_then(|s| version::parse(&s.version_name));
                log::info!("CraftLauncher self-update check: installed={cur_pkg:?}, latest={:?}", latest.version);
                let newer = match (cur_ver.as_ref(), latest.version.as_ref()) {
                    (Some(cur), Some(rel)) => rel > cur,
                    _ => false,
                };
                if newer {
                    let mut st = state.lock().unwrap_or_else(|e| e.into_inner());
                    st.launcher_latest = Some(latest.clone());
                    st.events.push(Event::LauncherUpdate(latest));
                }
            }

            let now = unix_now();
            state.lock().unwrap_or_else(|e| e.into_inner()).events.push(Event::CheckFinished {
                at: now,
                source: Source::GitHubApi,
                rate_limited_until: None,
            });
            bridge.wake();
        });
    }

    fn run_list_versions(&self, app: String) {
        let Some(spec) = app_spec(&app) else {
            return;
        };
        let bridge = Arc::clone(&self.bridge);
        let state = Arc::clone(&self.state);
        std::thread::spawn(move || {
            let cached = state.lock().unwrap_or_else(|e| e.into_inner()).releases.get(&app).cloned();
            let result = if let Some(list) = cached.filter(|v| !v.is_empty()) {
                Ok(list)
            } else {
                let url = format!("https://api.github.com/repos/{}/releases?per_page=20", spec.repo);
                Self::fetch_releases_cached(&bridge, &app, &url)
            };
            if let Ok(ref list) = result {
                state.lock().unwrap_or_else(|e| e.into_inner()).releases.insert(app.clone(), list.clone());
            }
            Self::push_event(&state, Event::Versions { app, result }, &bridge);
        });
    }

    pub fn start_install_for(
        state: &Arc<Mutex<BackendState>>,
        bridge: &Arc<dyn AndroidBridge>,
        app: String,
        tag: Option<String>,
    ) {
        let Some(spec) = app_spec(&app) else {
            return;
        };
        let (rel, installed) = {
            let st = state.lock().unwrap_or_else(|e| e.into_inner());
            let list = st.releases.get(&app);
            let rel = match (&tag, list) {
                (Some(t), Some(l)) => l.iter().find(|r| r.tag == *t).cloned(),
                (None, Some(l)) => l.first().cloned(),
                _ => None,
            };
            (rel, st.installed.get(&app).cloned())
        };
        let Some(rel) = rel else {
            Self::push_event(
                state,
                Event::JobFinished { app, result: Err("Nenhuma release encontrada ainda. Toque em Atualizar.".into()) },
                bridge,
            );
            return;
        };
        let Some(apk) = rel.assets.iter().find(|a| a.name.to_ascii_lowercase().ends_with(".apk")) else {
            Self::push_event(
                state,
                Event::JobFinished { app, result: Err(format!("Release {} não contém arquivo .apk.", rel.tag)) },
                bridge,
            );
            return;
        };
        let is_downgrade = match (installed.and_then(|i| version::parse(&i.version_name)), rel.version.as_ref()) {
            (Some(cur), Some(target)) => target < &cur,
            _ => false,
        };
        // If the APK is already downloaded on disk, launch Android's installer immediately!
        if bridge.has_downloaded_apk(&app, &apk.name)
            && bridge.install_downloaded_apk(&app, &apk.name, spec.package_name, is_downgrade)
        {
            let mut st = state.lock().unwrap_or_else(|e| e.into_inner());
            st.active_jobs.insert(app.clone(), true);
            st.events.push(Event::ReadyToInstall { app: app.clone(), ready: true });
            st.events.push(Event::Progress { app, phase: JobPhase::Installing });
            drop(st);
            bridge.wake();
            return;
        }
        {
            let mut st = state.lock().unwrap_or_else(|e| e.into_inner());
            st.active_jobs.insert(app.clone(), true);
            st.events.push(Event::Progress {
                app: app.clone(),
                phase: JobPhase::Downloading { done: 0, total: apk.size },
            });
        }
        bridge.wake();
        bridge.start_download_only(&app, &apk.url, &apk.name, spec.package_name, is_downgrade);
    }

    fn start_launcher_self_update(&self) {
        let rel = self.state.lock().unwrap_or_else(|e| e.into_inner()).launcher_latest.clone();
        let Some(rel) = rel else { return };
        let Some(apk) = rel.assets.iter().find(|a| a.name.to_ascii_lowercase().ends_with(".apk")) else { return };
        if self.bridge.has_downloaded_apk(LAUNCHER_ID, &apk.name)
            && self.bridge.install_downloaded_apk(LAUNCHER_ID, &apk.name, "ai.storyteller.craftlauncher.tablet", false)
        {
            Self::push_event(
                &self.state,
                Event::Progress { app: LAUNCHER_ID.into(), phase: JobPhase::Installing },
                &self.bridge,
            );
            return;
        }
        Self::push_event(
            &self.state,
            Event::Progress { app: LAUNCHER_ID.into(), phase: JobPhase::Downloading { done: 0, total: apk.size } },
            &self.bridge,
        );
        self.bridge.start_download_only(
            LAUNCHER_ID,
            &apk.url,
            &apk.name,
            "ai.storyteller.craftlauncher.tablet",
            false,
        );
    }
}

impl Backend for AndroidBackend {
    fn has_active_jobs(&self) -> bool {
        let st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        !st.active_jobs.is_empty() || !st.install_queue.is_empty()
    }

    fn nightly_available(&self) -> bool {
        false
    }

    fn send(&mut self, command: Command) {
        match command {
            Command::Detect => self.run_detect(),
            Command::CheckForUpdates { .. } => self.run_check_updates(),
            Command::ListVersions { app } => self.run_list_versions(app),
            Command::Install { app } | Command::Replace { app, .. } => Self::start_install_for(&self.state, &self.bridge, app, None),
            Command::InstallChosen { app, tag, .. } => Self::start_install_for(&self.state, &self.bridge, app, Some(tag)),
            Command::InstallAll { apps } => {
                let mut iter = apps.into_iter();
                if let Some(first) = iter.next() {
                    let rest: Vec<String> = iter.collect();
                    self.state.lock().unwrap_or_else(|e| e.into_inner()).install_queue = rest;
                    Self::start_install_for(&self.state, &self.bridge, first, None);
                }
            }
            Command::Cancel { app } | Command::Pause { app } => {
                self.bridge.cancel_download(&app);
                let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
                st.active_jobs.remove(&app);
                st.install_queue.retain(|id| id != &app);
                st.events.push(Event::JobFinished { app, result: Err(artcraft_launcher_core::protocol::CANCELLED.into()) });
                self.bridge.wake();
            }
            Command::Launch { app, .. } => {
                if let Some(spec) = app_spec(&app)
                    && let Err(e) = self.bridge.launch_package(spec.package_name)
                {
                    Self::push_event(&self.state, Event::Notice { app, result: Err(e) }, &self.bridge);
                }
            }
            Command::Uninstall { app } => {
                if let Some(spec) = app_spec(&app) {
                    match self.bridge.uninstall_package(spec.package_name) {
                        Ok(()) => Self::push_event(&self.state, Event::Notice { app, result: Ok("Solicitada desinstalação no Android.".into()) }, &self.bridge),
                        Err(e) => Self::push_event(&self.state, Event::Notice { app, result: Err(e) }, &self.bridge),
                    }
                }
            }
            Command::UpdateLauncher => self.start_launcher_self_update(),
            _ => {}
        }
    }

    fn poll(&mut self) -> Vec<Event> {
        std::mem::take(&mut self.state.lock().unwrap_or_else(|e| e.into_inner()).events)
    }

    fn launcher_kind(&self) -> Option<PackageKind> {
        Some(PackageKind::AppImage)
    }

    fn capabilities(&self) -> Capabilities {
        Capabilities {
            manage_apps: true,
            reveal_label: "Android",
            self_update: true,
            desktop_shortcuts: false,
        }
    }

    fn platform(&self) -> Option<Platform> {
        Some(Platform { os: Os::Linux, arch: Arch::Arm64 })
    }

    fn download_size(&self, app: &str) -> Option<(PackageKind, u64)> {
        let st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        let rel = st.releases.get(app)?.first()?;
        let apk = rel.assets.iter().find(|a| a.name.to_ascii_lowercase().ends_with(".apk"))?;
        Some((PackageKind::AppImage, apk.size))
    }

    fn now(&self) -> i64 {
        unix_now()
    }
}

pub fn unix_now() -> i64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_secs() as i64)
}

/// Parse GitHub REST `/releases` JSON array into `artcraft_launcher_core::release::Release` list.
pub fn parse_github_releases(json_str: &str) -> Result<Vec<Release>, String> {
    let arr: Vec<Value> = serde_json::from_str(json_str).map_err(|e| format!("JSON inválido do GitHub: {e}"))?;
    let mut out = Vec::with_capacity(arr.len());
    for item in arr {
        if item["draft"].as_bool().unwrap_or(false) {
            continue;
        }
        let tag = item["tag_name"].as_str().unwrap_or_default().to_string();
        if tag.is_empty() {
            continue;
        }
        let name = item["name"].as_str().filter(|s| !s.is_empty()).unwrap_or(&tag).to_string();
        let published_at = item["published_at"].as_str().and_then(|s| s.parse::<jiff::Timestamp>().ok()).map(|t| t.as_second());
        let html_url = item["html_url"].as_str().unwrap_or_default().to_string();
        let notes = item["body"].as_str().unwrap_or_default().chars().take(16_384).collect();
        let prerelease = item["prerelease"].as_bool().unwrap_or(false);
        let assets = item["assets"]
            .as_array()
            .map(|a| {
                a.iter()
                    .filter_map(|x| {
                        let aname = x["name"].as_str()?.to_string();
                        let url = x["browser_download_url"].as_str()?.to_string();
                        let size = x["size"].as_u64().unwrap_or(0);
                        Some(Asset { name: aname, size, url, sha256: None })
                    })
                    .collect()
            })
            .unwrap_or_default();
        out.push(Release {
            version: version::parse(&tag),
            tag,
            name,
            published_at,
            html_url,
            notes,
            prerelease,
            assets,
        });
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_github_releases_and_extracts_apk_asset_and_date() {
        let sample = r#"[
          {
            "tag_name": "v1.32",
            "name": "FilmCraft v1.32",
            "published_at": "2026-12-16T12:14:37Z",
            "html_url": "https://github.com/Suri-jpg/filmcraft/releases/tag/v1.32",
            "body": "Novo Menu Radial e Pasta de Fontes",
            "draft": false,
            "prerelease": false,
            "assets": [
              {
                "name": "FilmCraft-v1.32.apk",
                "size": 77900000,
                "browser_download_url": "https://github.com/Suri-jpg/filmcraft/releases/download/v1.32/FilmCraft-v1.32.apk"
              }
            ]
          }
        ]"#;
        let list = parse_github_releases(sample).unwrap();
        assert_eq!(list.len(), 1);
        assert_eq!(list[0].tag, "v1.32");
        assert_eq!(list[0].version, version::parse("1.32.0"));
        assert!(list[0].published_at.is_some());
        assert_eq!(list[0].assets.len(), 1);
        assert_eq!(list[0].assets[0].name, "FilmCraft-v1.32.apk");
    }

    #[test]
    fn tablet_apps_contains_all_four_forks() {
        assert_eq!(TABLET_APPS.len(), 4);
        assert!(app_spec("effectcraft").is_some());
        assert!(app_spec("filmcraft").is_some());
        assert!(app_spec("vectorcraft").is_some());
        assert!(app_spec("photocraft").is_some());
    }
}
