# VIPTV — Digital STB & CATV Experience for Android TV

**VIPTV** is an Android TV application designed to replicate a real **Digital Set-Top Box (STB) / Cable TV (CATV)** viewing experience for Free-To-Air (FTA) live channels.

Unlike typical IPTV mobile ports, VIPTV prioritizes the **10-foot TV experience**: instant full-screen playback on boot, ultra-fast channel zapping, direct number key (0-9) tuning, a non-intrusive quick guide sidebar, and classic broadcast info banners.

---

## 📺 Key STB / CATV Features

- **⚡ Instant Boot-to-LiveTV**: Boots straight into the last watched channel in full screen with zero menu delays.
- **🔢 Direct Number Tuning (0-9 Numpad)**: Type channel numbers (e.g., `1` `0` `5`) on your TV remote to instantly tune with on-screen OSD feedback and a 1.2-second debounce timer.
- **🚀 Ultra-Fast Channel Zapping**: Fine-tuned AndroidX Media3 / ExoPlayer low-latency pipeline with pre-warmed buffers ($<1\text{s}$ tuning).
- **📋 Non-Intrusive Quick Guide (Sidebar)**: Press `OK` / `Enter` or `Left` to slide in the channel guide and category filter while the live stream continues in the background.
- **🏷️ STB Channel Info Banner**: Bottom OSD displays Channel Number (`CH 101`), Channel Logo, Name, Category pill, Stream resolution badge (`1080p FHD`, `720p HD`), Frame Rate (`50fps`/`60fps`), and digital clock. Auto-hides after 4.5 seconds.
- **🔄 Last Channel Recall**: Press `BACK` once to instantly flip back and forth between your two most recently viewed channels.
- **⭐ Channel Favorites**: Long-press `OK` on any channel in the quick guide to mark/unmark favorites.
- **📡 Automatic GitHub Playlist Sync**:
  - Automatically syncs from: `https://raw.githubusercontent.com/ketupatel255/viptv/main/m3u/tv.m3u`
  - Includes an embedded offline copy (`assets/tv.m3u`) so channels play instantly right out of the box even without waiting for remote network fetch.

---

## 🎮 TV Remote Control Key Map

| Remote Button | Action |
| :--- | :--- |
| **0 – 9 (Numpad)** | Direct channel number dialing with clean top-right digital STB display (`105`) |
| **▲ / CH+ / Page Up** | Next Channel (Instant Zap) |
| **▼ / CH- / Page Down** | Previous Channel (Instant Zap) |
| **OK / Enter / Center** | Open Quick Guide sidebar (when drawer is closed) / Tune channel (when inside drawer) |
| **◄ Left** | Open Quick Guide sidebar / Jump to Category filter |
| **► Right / INFO** | Show Channel Info Banner |
| **Long Press OK** | Toggle Favorite for focused channel |
| **BACK** | Close Drawer / Hide Banner $\to$ **Last Channel Recall** $\to$ Double press to exit |

---

## 📦 Ready-to-Install APK

The compiled debug APK is located at:
- `VIPTV-v1.0.0.apk` (in the project root)
- Or `app/build/outputs/apk/debug/app-debug.apk`

### Sideloading onto Android TV / Fire TV:
1. **Via ADB**:
   ```bash
   adb connect <TV_IP_ADDRESS>
   adb install -r VIPTV-v1.0.0.apk
   ```
2. **Via Downloader App / USB Drive**:
   - Copy `VIPTV-v1.0.0.apk` to a USB stick or upload to your GitHub repository `https://github.com/ketupatel255/viptv` under Releases, then enter the direct URL in the TV's Downloader app.
