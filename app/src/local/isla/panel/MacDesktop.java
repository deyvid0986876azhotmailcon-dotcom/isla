// SPDX-License-Identifier: GPL-3.0-or-later

package local.isla.panel;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure configuration, geometry resolution, and scrcpy command builder for macOS "Desktop on a
 * computer" mode. Kept free of Android framework imports so host-side unit tests run directly.
 */
final class MacDesktop {
    static final int MIN_WIDTH = 640, MAX_WIDTH = 3840;
    static final int MIN_HEIGHT = 480, MAX_HEIGHT = 2560;
    static final int DEFAULT_WIDTH = 1920, DEFAULT_HEIGHT = 1080, DEFAULT_DPI = 160;
    static final String VIDEO_BIT_RATE = "24M";
    static final String PACKAGE_ID = "local.isla.panel";
    static final String SCRCPY_RELEASES_URL = "https://github.com/Genymobile/scrcpy/releases";

    private MacDesktop() { }

    enum HostOs {
        MACOS("macOS", "scrcpy", "brew install scrcpy && brew install --cask android-platform-tools", "ralt"),
        WINDOWS("Windows", "scrcpy.exe", "winget install Genymobile.scrcpy", "rctrl"),
        LINUX("Linux", "scrcpy", "sudo apt install scrcpy", "rctrl");

        final String label;
        private final String exe;
        private final String installCmd;
        private final String shortcut;

        HostOs(String label, String exe, String installCmd, String shortcut) {
            this.label = label;
            this.exe = exe;
            this.installCmd = installCmd;
            this.shortcut = shortcut;
        }

        String executable() { return exe; }
        String installCommand() { return installCmd; }
        String shortcutMod() { return shortcut; }

        static HostOs fromName(String name) {
            if (name != null) {
                for (HostOs o : values()) if (o.name().equals(name)) return o;
            }
            return MACOS;
        }
    }

    enum Mode {
        VIRTUAL_UHID,
        MIRROR_UHID,
        VIRTUAL_SDK,
        MIRROR_SDK,
        EXTERNAL_DISPLAY;

        boolean usesScrcpy() { return this != EXTERNAL_DISPLAY; }
        boolean usesVirtualDisplay() { return this == VIRTUAL_UHID || this == VIRTUAL_SDK; }
        boolean usesMirror() { return this == MIRROR_UHID || this == MIRROR_SDK; }

        static boolean supportsVirtualDisplay(int sdkInt) { return sdkInt >= 29; }
        static boolean supportsUhid(int sdkInt) { return sdkInt >= 30; }
        static boolean supportsAudioForward(int sdkInt) { return sdkInt >= 30; }

        boolean isSupportedOn(int sdkInt) {
            switch (this) {
                case VIRTUAL_UHID: return sdkInt >= 35;
                case MIRROR_UHID: return sdkInt >= 30;
                case VIRTUAL_SDK: return sdkInt >= 29;
                case MIRROR_SDK:
                case EXTERNAL_DISPLAY:
                default:
                    return true;
            }
        }

        static Mode[] supportedModesForApi(int sdkInt) {
            List<Mode> out = new ArrayList<>();
            for (Mode m : values()) if (m.isSupportedOn(sdkInt)) out.add(m);
            return out.toArray(new Mode[0]);
        }

        static Mode defaultModeForApi(int sdkInt) {
            if (sdkInt >= 35) return VIRTUAL_UHID;
            if (sdkInt >= 30) return MIRROR_UHID;
            if (sdkInt >= 29) return VIRTUAL_SDK;
            return MIRROR_SDK;
        }

        static Mode fromName(String name, int sdkInt) {
            if (name != null) {
                for (Mode m : values()) {
                    if (m.name().equals(name) && m.isSupportedOn(sdkInt)) return m;
                }
            }
            return defaultModeForApi(sdkInt);
        }
    }

    enum Preset {
        AUTO(0, 0, 0, "Auto"),
        FHD_16_9(1920, 1080, 160, "1920\u00d71080 (16:9)"),
        QHD_16_9(2560, 1440, 220, "2560\u00d71440 (16:9)"),
        WXGA_16_10(1440, 900, 144, "1440\u00d7900 (16:10)"),
        WUXGA_16_10(1920, 1200, 160, "1920\u00d71200 (16:10)"),
        WQXGA_16_10(2560, 1600, 220, "2560\u00d71600 (16:10)"),
        HD_16_9(1280, 720, 120, "1280\u00d7720 (16:9)"),
        CUSTOM(-1, -1, 0, "Custom");

        final int width, height, dpi;
        final String label;

        Preset(int width, int height, int dpi, String label) {
            this.width = width;
            this.height = height;
            this.dpi = dpi;
            this.label = label;
        }

        static Preset fromName(String name) {
            if (name != null) {
                for (Preset p : values()) if (p.name().equals(name)) return p;
            }
            return AUTO;
        }
    }

    static final class Config {
        boolean enabled;
        boolean setupDone;
        boolean forwardAudio = true;
        boolean turnScreenOff = true;
        boolean naturalScroll;
        boolean hideOverlay = true;
        HostOs hostOs = HostOs.MACOS;
        Mode mode = Mode.VIRTUAL_UHID;
        Preset preset = Preset.AUTO;
        int customWidth = DEFAULT_WIDTH;
        int customHeight = DEFAULT_HEIGHT;
    }

    static boolean effectiveHideOverlay(Config cfg) {
        return cfg != null && cfg.enabled && cfg.hideOverlay;
    }

    static boolean effectiveNaturalScroll(Config cfg) {
        return cfg != null && cfg.enabled && cfg.naturalScroll;
    }

    static int clampWidth(int w) {
        int clamped = Math.max(MIN_WIDTH, Math.min(MAX_WIDTH, w));
        return clamped & ~1;
    }

    static int clampHeight(int h) {
        int clamped = Math.max(MIN_HEIGHT, Math.min(MAX_HEIGHT, h));
        return clamped & ~1;
    }

    static int recommendedDpi(int w, int h) {
        int longest = Math.max(w, h);
        if (longest >= 2560) return 220;
        if (longest >= 1920) return 160;
        if (longest >= 1440) return 144;
        return 120;
    }

    static int clampDpi(int dpi, int w, int h) {
        if (dpi >= 120 && dpi <= 1000) return dpi;
        return recommendedDpi(w, h);
    }

    /** Resolves landscape {width, height, ppi} for macOS panel and scrcpy virtual display. */
    static int[] resolveGeometry(Config cfg, int displayW, int displayH, int displayDpi) {
        Preset p = cfg != null && cfg.preset != null ? cfg.preset : Preset.AUTO;
        if (p == Preset.AUTO) {
            int w = Math.max(displayW, displayH);
            int h = Math.min(displayW, displayH);
            if (w < 1280 || h < 720) {
                w = DEFAULT_WIDTH;
                h = DEFAULT_HEIGHT;
            }
            if (w > 2560) {
                h = Math.round(h * (2560f / w));
                w = 2560;
            }
            w &= ~1;
            h &= ~1;
            int ppi = clampDpi(displayDpi, w, h);
            return new int[] {w, h, ppi};
        }
        if (p == Preset.CUSTOM) {
            int rawW = cfg != null ? cfg.customWidth : DEFAULT_WIDTH;
            int rawH = cfg != null ? cfg.customHeight : DEFAULT_HEIGHT;
            int w = clampWidth(Math.max(rawW, rawH));
            int h = clampHeight(Math.min(rawW, rawH));
            return new int[] {w, h, recommendedDpi(w, h)};
        }
        return new int[] {p.width, p.height, p.dpi};
    }

    static String panelSpec(int[] geom) {
        return geom[0] + "x" + geom[1] + "@" + geom[2];
    }

    static String resolutionSummary(Config cfg, int displayW, int displayH, int displayDpi) {
        int[] g = resolveGeometry(cfg, displayW, displayH, displayDpi);
        return g[0] + "\u00d7" + g[1];
    }

    static String buildCommand(Config cfg, int displayW, int displayH, int displayDpi) {
        return buildCommand(cfg, displayW, displayH, displayDpi, 35);
    }

    /** Builds the one-line scrcpy command for the selected host OS, mode, geometry, and API level. */
    static String buildCommand(Config cfg, int displayW, int displayH, int displayDpi, int sdkInt) {
        if (cfg == null || cfg.mode == null || !cfg.mode.usesScrcpy()) return "";
        HostOs os = cfg.hostOs != null ? cfg.hostOs : HostOs.MACOS;
        int[] g = resolveGeometry(cfg, displayW, displayH, displayDpi);
        StringBuilder sb = new StringBuilder(os.executable());
        if (cfg.mode == Mode.VIRTUAL_UHID) {
            sb.append(" --new-display=").append(g[0]).append('x').append(g[1]).append('/').append(g[2]);
            sb.append(" --start-app=").append(PACKAGE_ID);
            sb.append(" --no-vd-system-decorations");
            sb.append(" --fullscreen");
            sb.append(" --keyboard=uhid --mouse=uhid");
        } else if (cfg.mode == Mode.MIRROR_UHID) {
            sb.append(" --fullscreen");
            sb.append(" --keyboard=uhid --mouse=uhid");
            if (cfg.turnScreenOff) sb.append(" --turn-screen-off");
        } else if (cfg.mode == Mode.VIRTUAL_SDK) {
            sb.append(" --new-display=").append(g[0]).append('x').append(g[1]).append('/').append(g[2]);
            sb.append(" --start-app=").append(PACKAGE_ID);
            sb.append(" --no-vd-system-decorations");
            sb.append(" --fullscreen");
        } else if (cfg.mode == Mode.MIRROR_SDK) {
            sb.append(" --fullscreen");
            if (cfg.turnScreenOff) sb.append(" --turn-screen-off");
        }
        sb.append(" --video-bit-rate=").append(VIDEO_BIT_RATE);
        sb.append(" --shortcut-mod=").append(os.shortcutMod());
        sb.append(" --stay-awake");
        if (!cfg.forwardAudio && Mode.supportsAudioForward(sdkInt)) sb.append(" --no-audio");
        return sb.toString();
    }
}
