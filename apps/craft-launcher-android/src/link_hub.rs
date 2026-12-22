//! Open Design **Craft Link Hub** overlay inside `CraftLauncher` Android.
//!
//! Acts as the official `hub` role from `craft-ipc/PROTOCOL.md` without modifying upstream
//! `crates/ui-egui`: shows live split-screen peers, active `craft://` links with `epoch` and
//! `sha256`, unified fonts served directly via `CraftLinkProvider` (zero SAF needed), and
//! one-tap deep-link launch into the owning app.

use std::time::{Duration, Instant};

use egui::{Align2, Color32, CornerRadius, FontId, Order, Rect, Sense, Stroke, StrokeKind, Ui, pos2, vec2};
use serde_json::Value;

use crate::jni_bridge;

#[derive(Clone, Debug)]
pub struct LinkRecord {
    pub link_id: String,
    pub moniker: String,
    pub source_app: String,
    pub target_app: String,
    pub file_name: String,
    pub doc_name: String,
    pub epoch: u64,
    pub sha256: String,
    pub size: u64,
    pub updated_ms: u64,
}

#[derive(Clone, Debug)]
pub struct PeerRecord {
    pub app: String,
}

pub struct LinkHubState {
    pub open: bool,
    pub links: Vec<LinkRecord>,
    pub peers: Vec<PeerRecord>,
    pub served_fonts: usize,
    pub dirty: bool,
    last_refresh: Instant,
}

impl Default for LinkHubState {
    fn default() -> Self {
        Self {
            open: false,
            links: Vec::new(),
            peers: Vec::new(),
            served_fonts: 0,
            dirty: true,
            last_refresh: Instant::now() - Duration::from_secs(10),
        }
    }
}

impl LinkHubState {
    pub fn mark_dirty(&mut self) {
        self.dirty = true;
    }

    pub fn refresh_if_needed(&mut self) {
        let interval = if self.open { Duration::from_secs(4) } else { Duration::from_secs(15) };
        if !self.dirty && self.last_refresh.elapsed() < interval {
            return;
        }
        self.dirty = false;
        self.last_refresh = Instant::now();
        self.links = parse_links_json(&jni_bridge::list_craft_links());
        self.peers = parse_peers_json(&jni_bridge::list_live_peers());
        self.served_fonts = jni_bridge::shared_fonts_served_count();
    }

    pub fn show(&mut self, ctx: &egui::Context) {
        self.refresh_if_needed();
        self.draw_launcher_pill(ctx);
        let anim = ctx.animate_bool_with_time(egui::Id::unique("craft-link-hub-anim"), self.open, 0.16);
        if self.open || anim > 0.01 {
            self.draw_hub_modal(ctx, anim);
        }
    }

    fn draw_launcher_pill(&mut self, ctx: &egui::Context) {
        let screen = ctx.content_rect();
        let pill_size = vec2(126.0, 32.0);
        let pos = pos2(screen.max.x - pill_size.x - 16.0, screen.max.y - pill_size.y - 44.0);
        let font_pill_size = vec2(120.0, 32.0);
        let font_pos = pos2(pos.x - font_pill_size.x - 8.0, pos.y);
        let count = self.links.len();
        let has_peers = !self.peers.is_empty();

        egui::Area::new(egui::Id::unique("craft_install_fonts_pill"))
            .order(Order::Foreground)
            .fixed_pos(font_pos)
            .interactable(true)
            .show(ctx, |ui| {
                let (alloc, resp) = ui.allocate_exact_size(font_pill_size, Sense::click());
                let rect = if resp.is_pointer_button_down_on() { alloc.shrink(1.5) } else { alloc };
                let bg = if resp.hovered() {
                    Color32::from_rgba_unmultiplied(44, 36, 20, 245)
                } else {
                    Color32::from_rgba_unmultiplied(17, 20, 28, 236)
                };
                let p = ui.painter();
                p.rect_filled(rect.translate(vec2(0.0, 2.0)), CornerRadius::same(16), Color32::from_black_alpha(90));
                p.rect_filled(rect, CornerRadius::same(16), bg);
                p.rect_stroke(rect, CornerRadius::same(16), Stroke::new(1.0, Color32::from_rgba_unmultiplied(251, 191, 36, 110)), StrokeKind::Inside);
                p.circle_filled(pos2(rect.min.x + 14.0, rect.center().y), 3.4, Color32::from_rgb(251, 191, 36));
                p.text(
                    pos2(rect.min.x + 24.0, rect.center().y),
                    Align2::LEFT_CENTER,
                    "+ FONTES",
                    FontId::proportional(10.5),
                    Color32::WHITE,
                );
                let badge = Rect::from_center_size(pos2(rect.max.x - 18.0, rect.center().y), vec2(22.0, 18.0));
                p.rect_filled(badge, CornerRadius::same(9), Color32::from_white_alpha(24));
                p.text(badge.center(), Align2::CENTER_CENTER, self.served_fonts.to_string(), FontId::monospace(10.0), Color32::WHITE);
                if resp.clicked() {
                    jni_bridge::open_install_fonts_picker();
                }
            });

        egui::Area::new(egui::Id::unique("craft_link_hub_pill"))
            .order(Order::Foreground)
            .fixed_pos(pos)
            .interactable(true)
            .show(ctx, |ui| {
                let (alloc, resp) = ui.allocate_exact_size(pill_size, Sense::click());
                let rect = if resp.is_pointer_button_down_on() { alloc.shrink(1.5) } else { alloc };
                let bg = if self.open {
                    Color32::from_rgb(37, 99, 235)
                } else if resp.hovered() {
                    Color32::from_rgba_unmultiplied(28, 33, 46, 245)
                } else {
                    Color32::from_rgba_unmultiplied(17, 20, 28, 236)
                };
                let p = ui.painter();
                p.rect_filled(rect.translate(vec2(0.0, 2.0)), CornerRadius::same(16), Color32::from_black_alpha(90));
                p.rect_filled(rect, CornerRadius::same(16), bg);
                p.rect_stroke(rect, CornerRadius::same(16), Stroke::new(1.0, Color32::from_white_alpha(26)), StrokeKind::Inside);

                let dot_color = if has_peers { Color32::from_rgb(52, 211, 153) } else { Color32::from_rgb(96, 165, 250) };
                p.circle_filled(pos2(rect.min.x + 14.0, rect.center().y), 3.6, dot_color);
                p.text(
                    pos2(rect.min.x + 25.0, rect.center().y),
                    Align2::LEFT_CENTER,
                    "LINK HUB",
                    FontId::proportional(10.5),
                    Color32::WHITE,
                );
                let badge = Rect::from_center_size(pos2(rect.max.x - 18.0, rect.center().y), vec2(22.0, 18.0));
                p.rect_filled(badge, CornerRadius::same(9), Color32::from_white_alpha(24));
                p.text(badge.center(), Align2::CENTER_CENTER, count.to_string(), FontId::monospace(10.0), Color32::WHITE);

                if resp.clicked() {
                    self.open = !self.open;
                    if self.open {
                        self.dirty = true;
                    }
                }
            });
    }

    fn draw_hub_modal(&mut self, ctx: &egui::Context, anim: f32) {
        let screen = ctx.content_rect();
        let a = anim.clamp(0.0, 1.0);
        let alpha = (248.0 * a) as u8;
        let max_w = (screen.width() - 48.0).clamp(320.0, 740.0);
        let max_h = (screen.height() - 72.0).clamp(260.0, 520.0);
        let scale = 0.96 + 0.04 * a;
        let size = vec2(max_w * scale, max_h * scale);
        let rect = Rect::from_center_size(screen.center(), size);

        egui::Area::new(egui::Id::unique("craft_link_hub_backdrop"))
            .order(Order::Middle)
            .fixed_pos(screen.min)
            .interactable(true)
            .show(ctx, |ui| {
                let (_r, resp) = ui.allocate_exact_size(screen.size(), Sense::click());
                ui.painter().rect_filled(screen, CornerRadius::ZERO, Color32::from_black_alpha((150.0 * a) as u8));
                if resp.clicked() {
                    self.open = false;
                }
            });

        let mut close_clicked = false;
        let mut open_moniker: Option<String> = None;
        let mut delete_id: Option<String> = None;
        let mut refresh_clicked = false;
        let mut launch_app: Option<&'static str> = None;

        egui::Area::new(egui::Id::unique("craft_link_hub_panel"))
            .order(Order::Foreground)
            .fixed_pos(rect.min)
            .interactable(true)
            .show(ctx, |ui| {
                let frame = egui::Frame::new()
                    .fill(Color32::from_rgba_unmultiplied(17, 20, 28, alpha))
                    .stroke(Stroke::new(1.0, Color32::from_white_alpha((22.0 * a) as u8)))
                    .corner_radius(CornerRadius::same(16))
                    .shadow(egui::Shadow { offset: [0, 12], blur: 28, spread: 0, color: Color32::from_black_alpha((140.0 * a) as u8) })
                    .inner_margin(egui::Margin::same(18));

                frame.show(ui, |ui| {
                    ui.set_min_size(size - vec2(36.0, 36.0));
                    ui.set_max_size(size - vec2(36.0, 36.0));

                    // Header
                    ui.horizontal(|ui| {
                        ui.vertical(|ui| {
                            ui.label(egui::RichText::new("CRAFT LINK HUB").font(FontId::proportional(10.0)).color(Color32::from_rgb(96, 165, 250)));
                            ui.label(egui::RichText::new("Interligação Dinâmica da Suíte").font(FontId::proportional(16.0)).color(Color32::WHITE));
                        });
                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                            if hub_button(ui, "FECHAR", vec2(74.0, 30.0), false) {
                                close_clicked = true;
                            }
                            if hub_button(ui, "ATUALIZAR", vec2(92.0, 30.0), false) {
                                refresh_clicked = true;
                            }
                            if hub_button(ui, "+ FONTES", vec2(92.0, 30.0), false) {
                                jni_bridge::open_install_fonts_picker();
                            }
                        });
                    });

                    ui.add_space(10.0);

                    // Stats ribbon (tabular numbers)
                    ui.horizontal(|ui| {
                        stat_card(ui, "LINKS ATIVOS", &self.links.len().to_string(), Color32::from_rgb(96, 165, 250));
                        ui.add_space(8.0);
                        stat_card(ui, "APPS AO VIVO", &self.peers.len().to_string(), Color32::from_rgb(52, 211, 153));
                        ui.add_space(8.0);
                        stat_card(ui, "FONTES SERVIDAS", &self.served_fonts.to_string(), Color32::from_rgb(251, 191, 36));
                    });

                    ui.add_space(10.0);

                    // Quick launch row
                    ui.horizontal(|ui| {
                        ui.label(egui::RichText::new("ABRIR:").font(FontId::proportional(10.0)).color(Color32::from_gray(150)));
                        for (label, pkg) in [
                            ("EffectCraft", "ai.storyteller.effectcraft.tablet"),
                            ("FilmCraft", "ai.storyteller.filmcraft.tablet"),
                            ("VectorCraft", "ai.storyteller.vectorcraft.tablet"),
                            ("PhotoCraft", "ai.storyteller.photocraft.tablet"),
                        ] {
                            let online = self.peers.iter().any(|p| p.app == label.to_ascii_lowercase());
                            let btn_label = if online { format!("● {label}") } else { label.to_string() };
                            if hub_button(ui, &btn_label, vec2(110.0, 28.0), online) {
                                launch_app = Some(pkg);
                            }
                        }
                    });

                    ui.add_space(10.0);
                    ui.separator();
                    ui.add_space(8.0);

                    // Scrollable links list
                    egui::ScrollArea::vertical().id_salt("craft_link_hub_scroll").auto_shrink([false, false]).show(ui, |ui| {
                        if self.links.is_empty() {
                            ui.add_space(28.0);
                            ui.vertical_centered(|ui| {
                                ui.label(egui::RichText::new("Nenhum vínculo craft:// criado ainda.").font(FontId::proportional(13.0)).color(Color32::from_gray(185)));
                                ui.add_space(4.0);
                                ui.label(
                                    egui::RichText::new("Use o botão LINK na barra Touch de qualquer app para enviar projetos entre FilmCraft, EffectCraft, VectorCraft e PhotoCraft com round-trip automático.")
                                        .font(FontId::proportional(11.0))
                                        .color(Color32::from_gray(135)),
                                );
                            });
                            return;
                        }
                        for rec in &self.links {
                            if let Some(action) = draw_link_row(ui, rec) {
                                match action {
                                    RowAction::Open(m) => open_moniker = Some(m),
                                    RowAction::Delete(id) => delete_id = Some(id),
                                }
                            }
                            ui.add_space(6.0);
                        }
                    });
                });
            });

        if close_clicked || ctx.input_mut(|i| i.consume_key(egui::Modifiers::NONE, egui::Key::Escape)) {
            self.open = false;
        }
        if refresh_clicked {
            self.dirty = true;
        }
        if let Some(pkg) = launch_app {
            let _ = jni_bridge::launch_package(pkg);
        }
        if let Some(moniker) = open_moniker {
            jni_bridge::open_url(&moniker);
        }
        if let Some(id) = delete_id {
            jni_bridge::delete_craft_link(&id);
            self.dirty = true;
        }
    }
}

enum RowAction {
    Open(String),
    Delete(String),
}

fn draw_link_row(ui: &mut Ui, rec: &LinkRecord) -> Option<RowAction> {
    let mut action = None;
    let frame = egui::Frame::new()
        .fill(Color32::from_rgba_unmultiplied(24, 29, 41, 235))
        .stroke(Stroke::new(1.0, Color32::from_white_alpha(18)))
        .corner_radius(CornerRadius::same(10))
        .inner_margin(egui::Margin::symmetric(12, 10));

    frame.show(ui, |ui| {
        ui.horizontal(|ui| {
            ui.vertical(|ui| {
                ui.label(egui::RichText::new(&rec.doc_name).font(FontId::proportional(13.0)).color(Color32::WHITE));
                let meta = format!(
                    "{} → {}  ·  v{}  ·  {}  ·  {}",
                    rec.source_app,
                    rec.target_app,
                    rec.epoch,
                    human_size(rec.size),
                    short_hash(&rec.sha256)
                );
                ui.label(egui::RichText::new(meta).font(FontId::monospace(10.0)).color(Color32::from_gray(165)));
            });
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                if hub_button(ui, "REMOVER", vec2(74.0, 28.0), false) {
                    action = Some(RowAction::Delete(rec.link_id.clone()));
                }
                if hub_button(ui, "ABRIR", vec2(66.0, 28.0), true) {
                    let uri = if rec.moniker.is_empty() {
                        format!("craft://{}/doc/file/{}?link_id={}&file={}", rec.target_app, rec.file_name, rec.link_id, rec.file_name)
                    } else {
                        rec.moniker.clone()
                    };
                    action = Some(RowAction::Open(uri));
                }
            });
        });
    });
    action
}

fn stat_card(ui: &mut Ui, label: &str, value: &str, accent: Color32) {
    let frame = egui::Frame::new()
        .fill(Color32::from_rgba_unmultiplied(24, 29, 41, 220))
        .stroke(Stroke::new(1.0, Color32::from_white_alpha(16)))
        .corner_radius(CornerRadius::same(10))
        .inner_margin(egui::Margin::symmetric(14, 8));
    frame.show(ui, |ui| {
        ui.set_min_width(132.0);
        ui.label(egui::RichText::new(label).font(FontId::proportional(9.5)).color(Color32::from_gray(155)));
        ui.label(egui::RichText::new(value).font(FontId::monospace(18.0)).color(accent));
    });
}

fn hub_button(ui: &mut Ui, label: &str, size: egui::Vec2, accent: bool) -> bool {
    let (alloc, resp) = ui.allocate_exact_size(size, Sense::click());
    let rect = if resp.is_pointer_button_down_on() { alloc.shrink(1.2) } else { alloc };
    let bg = if accent {
        if resp.is_pointer_button_down_on() { Color32::from_rgb(29, 78, 216) } else { Color32::from_rgb(37, 99, 235) }
    } else if resp.hovered() {
        Color32::from_rgba_unmultiplied(45, 53, 72, 240)
    } else {
        Color32::from_rgba_unmultiplied(30, 36, 50, 220)
    };
    let p = ui.painter();
    p.rect_filled(rect, CornerRadius::same(7), bg);
    p.rect_stroke(rect, CornerRadius::same(7), Stroke::new(1.0, Color32::from_white_alpha(20)), StrokeKind::Inside);
    p.text(rect.center(), Align2::CENTER_CENTER, label, FontId::proportional(10.0), Color32::WHITE);
    resp.clicked()
}

fn short_hash(sha: &str) -> String {
    let hex = sha.strip_prefix("sha256:").unwrap_or(sha);
    if hex.len() >= 8 { format!("#{}", &hex[..8]) } else { "—".into() }
}

fn human_size(bytes: u64) -> String {
    if bytes >= 1024 * 1024 {
        format!("{:.1} MB", bytes as f64 / (1024.0 * 1024.0))
    } else if bytes >= 1024 {
        format!("{:.0} KB", bytes as f64 / 1024.0)
    } else {
        format!("{bytes} B")
    }
}

fn parse_links_json(raw: &str) -> Vec<LinkRecord> {
    let Ok(arr) = serde_json::from_str::<Vec<Value>>(raw) else { return Vec::new() };
    let mut out = Vec::with_capacity(arr.len());
    for item in arr {
        let link_id = item["link_id"].as_str().unwrap_or_default().to_string();
        if link_id.is_empty() {
            continue;
        }
        out.push(LinkRecord {
            link_id,
            moniker: item["moniker"].as_str().unwrap_or_default().to_string(),
            source_app: item["source_app"].as_str().unwrap_or("craft").to_string(),
            target_app: item["target_app"].as_str().unwrap_or("craft").to_string(),
            file_name: item["file_name"].as_str().unwrap_or_default().to_string(),
            doc_name: item["doc_name"].as_str().unwrap_or("Documento").to_string(),
            epoch: item["epoch"].as_u64().unwrap_or(1),
            sha256: item["sha256"].as_str().unwrap_or_default().to_string(),
            size: item["size"].as_u64().unwrap_or(0),
            updated_ms: item["updated_ms"].as_u64().unwrap_or(0),
        });
    }
    out.sort_by_key(|r| std::cmp::Reverse(r.updated_ms));
    out
}

fn parse_peers_json(raw: &str) -> Vec<PeerRecord> {
    let Ok(arr) = serde_json::from_str::<Vec<Value>>(raw) else { return Vec::new() };
    arr.into_iter()
        .filter_map(|item| {
            let app = item["app"].as_str()?.to_string();
            Some(PeerRecord { app })
        })
        .collect()
}
