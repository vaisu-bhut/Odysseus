//! Calm Inbox: a small window in the bottom-right corner of the screen that shows messages
//! sent from the phone, and the notes written on it. It lives in the tray, starts with Windows,
//! and only one copy runs. The page in ../src does the talking to the inbox and the notes service;
//! this side handles the window, the tray, start-with-Windows, Windows notifications, opening
//! links, and (if you choose a folder) keeping each note there as a file.

use std::fs;
use std::path::PathBuf;

use tauri::menu::{Menu, MenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{AppHandle, LogicalPosition, Manager, WebviewWindow, WindowEvent};
use tauri_plugin_autostart::{MacosLauncher, ManagerExt};
use tauri_plugin_notification::NotificationExt;
use tauri_plugin_opener::OpenerExt;

const TRAY_ID: &str = "main";
const MARGIN: f64 = 12.0;

/// Puts the window in the bottom-right corner of the screen area the page reports (the work
/// area, so it sits above the taskbar), then shows it.
#[tauri::command]
fn place_bottom_right(window: WebviewWindow, left: f64, top: f64, width: f64, height: f64) -> Result<(), String> {
    let scale = window.scale_factor().map_err(|e| e.to_string())?;
    let size = window.outer_size().map_err(|e| e.to_string())?;
    let w = size.width as f64 / scale;
    let h = size.height as f64 / scale;
    let x = (left + width - w - MARGIN).max(left);
    let y = (top + height - h - MARGIN).max(top);
    window.set_position(LogicalPosition::new(x, y)).map_err(|e| e.to_string())?;
    window.show().map_err(|e| e.to_string())?;
    Ok(())
}

#[tauri::command]
fn set_pinned(window: WebviewWindow, pinned: bool) -> Result<(), String> {
    window.set_always_on_top(pinned).map_err(|e| e.to_string())
}

#[tauri::command]
fn hide_window(window: WebviewWindow) -> Result<(), String> {
    window.hide().map_err(|e| e.to_string())
}

#[tauri::command]
fn get_autostart(app: AppHandle) -> bool {
    app.autolaunch().is_enabled().unwrap_or(false)
}

#[tauri::command]
fn set_autostart(app: AppHandle, enabled: bool) -> Result<bool, String> {
    let launcher = app.autolaunch();
    if enabled {
        launcher.enable().map_err(|e| e.to_string())?;
    } else {
        launcher.disable().map_err(|e| e.to_string())?;
    }
    Ok(launcher.is_enabled().unwrap_or(false))
}

#[tauri::command]
fn notify(app: AppHandle, title: String, body: String) -> Result<(), String> {
    app.notification().builder().title(title).body(body).show().map_err(|e| e.to_string())
}

/// Opens web links from messages in the default browser. Nothing else can be opened.
#[tauri::command]
fn open_url(app: AppHandle, url: String) -> Result<(), String> {
    // The page finds links in any case ("Https://..."), so the scheme is checked the same way.
    let Some((scheme, rest)) = url.split_once("://") else {
        return Err("Only web links can be opened.".into());
    };
    let scheme = scheme.to_ascii_lowercase();
    if scheme != "https" && scheme != "http" {
        return Err("Only web links can be opened.".into());
    }
    app.opener().open_url(format!("{scheme}://{rest}"), None::<&str>).map_err(|e| e.to_string())
}

#[tauri::command]
fn set_unread(app: AppHandle, count: u32) {
    if let Some(tray) = app.tray_by_id(TRAY_ID) {
        let tip = if count == 0 { "Calm Inbox".to_string() } else { format!("Calm Inbox: {count} new") };
        let _ = tray.set_tooltip(Some(tip));
    }
}

/// One-time setup without typing the token: tools\set-inbox.ps1 writes setup.json into the app's
/// config folder; the page reads it once, saves the settings, and the file is deleted.
#[tauri::command]
fn take_setup_file(app: AppHandle) -> Result<Option<serde_json::Value>, String> {
    take_json_file(&app, "setup.json")
}

/// Same for the notes service: tools\set-notes.ps1 writes notes-setup.json.
#[tauri::command]
fn take_notes_setup_file(app: AppHandle) -> Result<Option<serde_json::Value>, String> {
    take_json_file(&app, "notes-setup.json")
}

/// No file: Ok(None). A file that cannot be used is still deleted (it holds a token), and the
/// error says why, so the page can show it instead of dropping it without a word.
fn take_json_file(app: &AppHandle, name: &str) -> Result<Option<serde_json::Value>, String> {
    let Ok(dir) = app.path().app_config_dir() else { return Ok(None) };
    let path = dir.join(name);
    let bytes = match fs::read(&path) {
        Ok(bytes) => bytes,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(None),
        Err(e) => return Err(format!("It could not be read ({e}).")),
    };
    let _ = fs::remove_file(&path);
    // Some editors start UTF-8 files with a byte order mark, which JSON does not allow.
    let text = bytes.strip_prefix(b"\xEF\xBB\xBF").unwrap_or(&bytes);
    serde_json::from_slice(text).map(Some).map_err(|e| format!("It is not valid JSON ({e})."))
}

// ------------------------------------------------------------------ notes as files

/// The folder chosen in Settings is kept here, on this side, so the page can only ever write
/// plain file names inside that one folder.
fn notes_folder_marker(app: &AppHandle) -> Option<PathBuf> {
    Some(app.path().app_config_dir().ok()?.join("notes-folder.txt"))
}

fn notes_folder(app: &AppHandle) -> Option<PathBuf> {
    let text = fs::read_to_string(notes_folder_marker(app)?).ok()?;
    let path = PathBuf::from(text.trim());
    if path.is_absolute() && path.is_dir() { Some(path) } else { None }
}

// The folder commands run off the main thread ("async"): a slow or offline network folder then
// keeps only that command waiting, never the window.

/// Sets (or, with an empty string, clears) the folder notes are kept in. Returns it as saved.
#[tauri::command(async)]
fn set_notes_folder(app: AppHandle, folder: String) -> Result<String, String> {
    let marker = notes_folder_marker(&app).ok_or("No settings folder.")?;
    let folder = folder.trim().trim_matches('"');
    if folder.is_empty() {
        let _ = fs::remove_file(&marker);
        return Ok(String::new());
    }
    let path = PathBuf::from(folder);
    if !path.is_absolute() {
        return Err("Use the full path of a folder, for example C:\\Users\\you\\OneDrive\\Notes".into());
    }
    fs::create_dir_all(&path).map_err(|e| format!("That folder cannot be used: {e}"))?;
    if let Some(dir) = marker.parent() {
        let _ = fs::create_dir_all(dir);
    }
    // Written aside and swapped in whole, so a note file being written at the same moment (on
    // another thread) never finds it empty or half written.
    let part = marker.with_extension("txt.part");
    if let Err(e) = fs::write(&part, path.to_string_lossy().as_bytes()).and_then(|()| fs::rename(&part, &marker)) {
        let _ = fs::remove_file(&part);
        return Err(e.to_string());
    }
    Ok(path.display().to_string())
}

/// A plain .md or .m4a file name: no folders, nothing Windows forbids in names. Dots inside are
/// fine ("Ideas... for the trip"): without a slash, a backslash or a leading dot a name cannot
/// leave the folder. notes.js checks the same rules before it sends a name.
fn valid_note_file_name(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= 200
        && (name.ends_with(".md") || name.ends_with(".m4a"))
        && !name.starts_with('.')
        && !name.chars().any(|c| c.is_control() || "/\\:*?\"<>|".contains(c))
        && is_calm_inbox_name(name)
}

/// Only names this widget makes: "2026-11-17 Title (2bd06921).md" or ".m4a". So even a folder
/// that also holds other files (Documents, a synced drive) can only ever have Calm Inbox's own
/// note files written or removed, never anything else in it.
fn is_calm_inbox_name(name: &str) -> bool {
    let Some(stem) = name.strip_suffix(".md").or_else(|| name.strip_suffix(".m4a")) else { return false };
    let date = stem.as_bytes();
    let is_date = date.len() > 11
        && date[..10].iter().enumerate().all(|(i, b)| if i == 4 || i == 7 { *b == b'-' } else { b.is_ascii_digit() })
        && date[10] == b' ';
    let Some(open) = stem.rfind(" (") else { return false };
    let Some(id) = stem[open + 2..].strip_suffix(')') else { return false };
    is_date && open > 10 && (1..=8).contains(&id.len()) && id.bytes().all(|b| b.is_ascii_alphanumeric())
}

/// Writes one note file into the chosen folder. The page sends raw bytes: the file name's length
/// (4 bytes, big-endian), the name (UTF-8), then the file's contents.
#[tauri::command(async)]
fn write_note_file(app: AppHandle, request: tauri::ipc::Request<'_>) -> Result<(), String> {
    let folder = notes_folder(&app).ok_or("No notes folder is set.")?;
    let tauri::ipc::InvokeBody::Raw(body) = request.body() else {
        return Err("No file contents.".into());
    };
    if body.len() < 4 || body.len() > 30 * 1024 * 1024 {
        return Err("File missing or too large.".into());
    }
    let name_len = u32::from_be_bytes([body[0], body[1], body[2], body[3]]) as usize;
    let name = body
        .get(4..4 + name_len)
        .and_then(|b| std::str::from_utf8(b).ok())
        .ok_or("Bad file name.")?;
    if !valid_note_file_name(name) {
        return Err("Bad file name.".into());
    }
    let bytes = &body[4 + name_len..];
    let part = folder.join(format!("{name}.part"));
    // Replaces an older copy of the same file in one step.
    let result = fs::write(&part, bytes).and_then(|()| fs::rename(&part, folder.join(name)));
    if result.is_err() {
        // A half-written .part would otherwise stay in the folder (and sync to other devices).
        let _ = fs::remove_file(&part);
    }
    result.map_err(|e| e.to_string())
}

#[tauri::command(async)]
fn remove_note_file(app: AppHandle, name: String) -> Result<(), String> {
    let folder = notes_folder(&app).ok_or("No notes folder is set.")?;
    if !valid_note_file_name(&name) {
        return Err("Bad file name.".into());
    }
    match fs::remove_file(folder.join(&name)) {
        Err(e) if e.kind() != std::io::ErrorKind::NotFound => Err(e.to_string()),
        _ => Ok(()),
    }
}

// ------------------------------------------------------------------ tokens

/// The inbox and notes tokens are kept out of the page's own storage: Windows encrypts them for
/// this Windows account (DPAPI) and they are written to the app's settings folder. Someone with
/// only the disk or a backup, or another Windows account, cannot read them.
fn secret_path(app: &AppHandle, name: &str) -> Result<PathBuf, String> {
    if !matches!(name, "inbox-token" | "notes-token") {
        return Err("Unknown secret.".into());
    }
    let dir = app.path().app_config_dir().map_err(|e| e.to_string())?;
    Ok(dir.join(format!("{name}.bin")))
}

/// The saved token, or nothing when none is saved.
#[tauri::command(async)]
fn get_secret(app: AppHandle, name: String) -> Result<Option<String>, String> {
    let path = secret_path(&app, &name)?;
    let sealed = match fs::read(&path) {
        Ok(bytes) => bytes,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(None),
        Err(e) => return Err(e.to_string()),
    };
    let plain = dpapi::unprotect(&sealed)?;
    String::from_utf8(plain).map(Some).map_err(|_| "The saved token is damaged. Enter it again in Settings.".into())
}

/// Saves a token (an empty one removes it).
#[tauri::command(async)]
fn set_secret(app: AppHandle, name: String, value: String) -> Result<(), String> {
    let path = secret_path(&app, &name)?;
    if value.is_empty() {
        return match fs::remove_file(&path) {
            Err(e) if e.kind() != std::io::ErrorKind::NotFound => Err(e.to_string()),
            _ => Ok(()),
        };
    }
    let sealed = dpapi::protect(value.as_bytes())?;
    if let Some(dir) = path.parent() {
        fs::create_dir_all(dir).map_err(|e| e.to_string())?;
    }
    // Written beside it first, then put in place in one step, so a crash never leaves half a token.
    let part = path.with_extension("bin.part");
    if let Err(e) = fs::write(&part, &sealed).and_then(|_| fs::rename(&part, &path)) {
        let _ = fs::remove_file(&part);
        return Err(e.to_string());
    }
    Ok(())
}

#[cfg(windows)]
mod dpapi {
    use core::ffi::c_void;
    use core::ptr::{null, null_mut};

    #[repr(C)]
    struct DataBlob {
        cb_data: u32,
        pb_data: *mut u8,
    }

    #[link(name = "crypt32")]
    extern "system" {
        fn CryptProtectData(data_in: *const DataBlob, description: *const u16, entropy: *const DataBlob,
            reserved: *mut c_void, prompt: *mut c_void, flags: u32, data_out: *mut DataBlob) -> i32;
        fn CryptUnprotectData(data_in: *const DataBlob, description: *mut *mut u16, entropy: *const DataBlob,
            reserved: *mut c_void, prompt: *mut c_void, flags: u32, data_out: *mut DataBlob) -> i32;
    }

    #[link(name = "kernel32")]
    extern "system" {
        fn LocalFree(mem: *mut c_void) -> *mut c_void;
    }

    /// Never show a Windows prompt; fail instead.
    const CRYPTPROTECT_UI_FORBIDDEN: u32 = 0x1;
    /// Mixed in by Windows so these files only open with the same value. Not a secret: the
    /// protection is the Windows account; this only keeps them apart from other programs' data.
    const ENTROPY: &[u8] = b"Calm Inbox token v1";

    fn run(input: &[u8], protect: bool) -> Result<Vec<u8>, String> {
        let data_in = DataBlob { cb_data: input.len() as u32, pb_data: input.as_ptr() as *mut u8 };
        let entropy = DataBlob { cb_data: ENTROPY.len() as u32, pb_data: ENTROPY.as_ptr() as *mut u8 };
        let mut out = DataBlob { cb_data: 0, pb_data: null_mut() };
        // SAFETY: the two input blobs point at live byte slices for the whole call, and Windows only
        // reads them. On success it allocates the output, which is copied and then freed below.
        let ok = unsafe {
            if protect {
                CryptProtectData(&data_in, null(), &entropy, null_mut(), null_mut(), CRYPTPROTECT_UI_FORBIDDEN, &mut out)
            } else {
                CryptUnprotectData(&data_in, null_mut(), &entropy, null_mut(), null_mut(), CRYPTPROTECT_UI_FORBIDDEN, &mut out)
            }
        };
        if ok == 0 || out.pb_data.is_null() {
            return Err(if protect {
                "Windows could not protect the token.".into()
            } else {
                "Windows could not open the saved token (another Windows account, or it is damaged). Enter it again in Settings.".into()
            });
        }
        // SAFETY: on success Windows returns cb_data bytes at pb_data, freed once with LocalFree.
        let bytes = unsafe { core::slice::from_raw_parts(out.pb_data, out.cb_data as usize) }.to_vec();
        unsafe {
            LocalFree(out.pb_data as *mut c_void);
        }
        Ok(bytes)
    }

    pub fn protect(plain: &[u8]) -> Result<Vec<u8>, String> {
        run(plain, true)
    }

    pub fn unprotect(sealed: &[u8]) -> Result<Vec<u8>, String> {
        run(sealed, false)
    }
}

#[cfg(not(windows))]
mod dpapi {
    pub fn protect(_plain: &[u8]) -> Result<Vec<u8>, String> {
        Err("Tokens can only be kept safely on Windows.".into())
    }

    pub fn unprotect(_sealed: &[u8]) -> Result<Vec<u8>, String> {
        Err("Tokens can only be kept safely on Windows.".into())
    }
}

fn show_main(app: &AppHandle) {
    if let Some(window) = app.get_webview_window("main") {
        let _ = window.unminimize();
        let _ = window.show();
        let _ = window.set_focus();
    }
}

fn toggle_main(app: &AppHandle) {
    if let Some(window) = app.get_webview_window("main") {
        if window.is_visible().unwrap_or(false) {
            let _ = window.hide();
        } else {
            show_main(app);
        }
    }
}

/// The window appears and disappears at once, without Windows' fade.
#[cfg(windows)]
fn no_window_fade(window: &WebviewWindow) {
    #[link(name = "dwmapi")]
    extern "system" {
        fn DwmSetWindowAttribute(hwnd: isize, attribute: u32, value: *const core::ffi::c_void, size: u32) -> i32;
    }
    const DWMWA_TRANSITIONS_FORCEDISABLED: u32 = 3;
    if let Ok(hwnd) = window.hwnd() {
        let disabled: i32 = 1;
        // SAFETY: a valid window handle and a 4-byte BOOL, as the API expects.
        unsafe {
            DwmSetWindowAttribute(hwnd.0 as isize, DWMWA_TRANSITIONS_FORCEDISABLED, &disabled as *const i32 as *const _, 4);
        }
    }
}

#[cfg(not(windows))]
fn no_window_fade(_window: &WebviewWindow) {}

/// Turns on start-with-Windows the first time the widget runs. After that the setting in the
/// widget decides, so turning it off sticks.
fn enable_autostart_once(app: &AppHandle) {
    let Ok(dir) = app.path().app_config_dir() else { return };
    let marker = dir.join("autostart-set");
    if marker.exists() {
        return;
    }
    let _ = fs::create_dir_all(&dir);
    if app.autolaunch().enable().is_ok() {
        let _ = fs::write(marker, b"1");
    }
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        // Must come first: a second launch just brings the running widget forward.
        .plugin(tauri_plugin_single_instance::init(|app, _args, _cwd| show_main(app)))
        .plugin(tauri_plugin_autostart::init(MacosLauncher::LaunchAgent, Some(vec!["--autostart"])))
        .plugin(tauri_plugin_notification::init())
        .plugin(tauri_plugin_opener::init())
        .invoke_handler(tauri::generate_handler![
            place_bottom_right,
            set_pinned,
            hide_window,
            get_autostart,
            set_autostart,
            notify,
            open_url,
            set_unread,
            take_setup_file,
            take_notes_setup_file,
            set_notes_folder,
            write_note_file,
            remove_note_file,
            get_secret,
            set_secret
        ])
        .setup(|app| {
            enable_autostart_once(app.handle());
            if let Some(window) = app.get_webview_window("main") {
                no_window_fade(&window);
            }

            let show = MenuItem::with_id(app, "show", "Show inbox", true, None::<&str>)?;
            let quit = MenuItem::with_id(app, "quit", "Quit Calm Inbox", true, None::<&str>)?;
            let menu = Menu::with_items(app, &[&show, &quit])?;
            let mut tray = TrayIconBuilder::with_id(TRAY_ID)
                .tooltip("Calm Inbox")
                .menu(&menu)
                .show_menu_on_left_click(false)
                .on_menu_event(|app, event| match event.id.as_ref() {
                    "show" => show_main(app),
                    "quit" => app.exit(0),
                    _ => {}
                })
                .on_tray_icon_event(|tray, event| {
                    if let TrayIconEvent::Click { button: MouseButton::Left, button_state: MouseButtonState::Up, .. } = event {
                        toggle_main(tray.app_handle());
                    }
                });
            if let Some(icon) = app.default_window_icon() {
                tray = tray.icon(icon.clone());
            }
            tray.build(app)?;
            Ok(())
        })
        // Closing the window hides it to the tray; Quit is in the tray menu.
        .on_window_event(|window, event| {
            if let WindowEvent::CloseRequested { api, .. } = event {
                api.prevent_close();
                let _ = window.hide();
            }
        })
        .run(tauri::generate_context!())
        .expect("Calm Inbox could not start");
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_calm_inbox_note_names_are_accepted() {
        assert!(valid_note_file_name("2026-11-17 Groceries for Friday (2bd06921).md"));
        assert!(valid_note_file_name("2026-11-17 Ideas... for the trip (bec2fa12).md"));
        assert!(valid_note_file_name("2026-11-17 Shed plan (2bd0).m4a"));
        assert!(!valid_note_file_name("My own notes.md"));
        assert!(!valid_note_file_name("2026-11-17 no id.md"));
        assert!(!valid_note_file_name("2026-11-17 Bad id (2bd0-69).md"));
        assert!(!valid_note_file_name("2026-11-17 Too long id (123456789).md"));
        assert!(!valid_note_file_name("20261117 Title (2bd06921).md"));
        assert!(!valid_note_file_name("2026-11-17 (2bd06921).md"));
        assert!(!valid_note_file_name("2026-11-17 Title (2bd06921).txt"));
        assert!(!valid_note_file_name("2026-11-17 a\\b (2bd06921).md"));
    }

    #[cfg(windows)]
    #[test]
    fn tokens_round_trip_and_tampering_fails() {
        let sealed = dpapi::protect(b"desktop-token-123").unwrap();
        assert!(!sealed.windows(17).any(|w| w == b"desktop-token-123"));
        assert_eq!(dpapi::unprotect(&sealed).unwrap(), b"desktop-token-123");
        let mut broken = sealed.clone();
        let last = broken.len() - 1;
        broken[last] ^= 0xff;
        assert!(dpapi::unprotect(&broken).is_err());
    }
}
