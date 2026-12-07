using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Text.Json;
using System.Windows;
using Microsoft.Win32;
using SanDen.Desktop.Models;

namespace SanDen.Desktop.Services;

public sealed class BackgroundHubSettings
{
    public bool BackgroundTrayEnabled { get; set; } = true;
    public bool NotificationsEnabled { get; set; } = true;
    public bool AutoStartWithWindows { get; set; } = false;
}

/// <summary>
/// Manages Windows System Tray background residence, startup registration (HKCU Run),
/// and WhatsApp-style Windows Action Center notifications for incoming chats & files.
/// </summary>
public sealed class TrayAndStartupService : IDisposable
{
    private const string RunRegKeyPath = @"Software\Microsoft\Windows\CurrentVersion\Run";
    private const string RunValueName = "SanDenDesktop";

    private readonly string _settingsPath;
    private readonly Action<string?, string?> _onRestoreChat;
    private readonly Action _onSyncNow;
    private readonly Action _onExitRequested;
    private readonly Action<BackgroundHubSettings>? _onSettingsChanged;

    private System.Windows.Forms.NotifyIcon? _notifyIcon;
    private System.Windows.Forms.ToolStripMenuItem? _bgMenuItem;
    private System.Windows.Forms.ToolStripMenuItem? _autoStartMenuItem;
    private System.Windows.Forms.ToolStripMenuItem? _notifMenuItem;

    private string? _lastNotifChannel;
    private string? _lastNotifTargetPeerId;
    private bool _shownMinimizeHint;

    public BackgroundHubSettings Settings { get; private set; }

    public TrayAndStartupService(
        Action<string?, string?> onRestoreChat,
        Action onSyncNow,
        Action onExitRequested,
        Action<BackgroundHubSettings>? onSettingsChanged = null)
    {
        _onRestoreChat = onRestoreChat;
        _onSyncNow = onSyncNow;
        _onExitRequested = onExitRequested;
        _onSettingsChanged = onSettingsChanged;

        var dir = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "SanDen");
        Directory.CreateDirectory(dir);
        _settingsPath = Path.Combine(dir, "background_settings.json");

        Settings = LoadSettings();
        Settings.AutoStartWithWindows = IsAutoStartRegistered();

        InitializeTrayIcon();
    }

    private BackgroundHubSettings LoadSettings()
    {
        try
        {
            if (File.Exists(_settingsPath))
            {
                var json = File.ReadAllText(_settingsPath);
                var loaded = JsonSerializer.Deserialize<BackgroundHubSettings>(json);
                if (loaded != null) return loaded;
            }
        }
        catch { }
        return new BackgroundHubSettings();
    }

    private void SaveSettings()
    {
        try
        {
            File.WriteAllText(_settingsPath, JsonSerializer.Serialize(Settings));
        }
        catch { }
    }

    private void InitializeTrayIcon()
    {
        try
        {
            Icon? icon = null;
            try
            {
                var uri = new Uri("pack://application:,,,/Assets/favicon.ico", UriKind.Absolute);
                var streamInfo = System.Windows.Application.GetResourceStream(uri);
                if (streamInfo != null)
                {
                    using var s = streamInfo.Stream;
                    icon = new Icon(s);
                }
            }
            catch { }
            icon ??= SystemIcons.Application;

            var menu = new System.Windows.Forms.ContextMenuStrip();
            var openItem = new System.Windows.Forms.ToolStripMenuItem("Open SanDen Hub");
            openItem.Font = new Font(openItem.Font, System.Drawing.FontStyle.Bold);
            openItem.Click += (_, _) => _onRestoreChat(null, null);

            var syncItem = new System.Windows.Forms.ToolStripMenuItem("Sync Mesh Now");
            syncItem.Click += (_, _) => _onSyncNow();

            _bgMenuItem = new System.Windows.Forms.ToolStripMenuItem("Keep Running in Background")
            {
                Checked = Settings.BackgroundTrayEnabled,
                CheckOnClick = true
            };
            _bgMenuItem.Click += (_, _) => SetBackgroundTrayEnabled(_bgMenuItem.Checked);

            _autoStartMenuItem = new System.Windows.Forms.ToolStripMenuItem("Start with Windows (Background)")
            {
                Checked = Settings.AutoStartWithWindows,
                CheckOnClick = true
            };
            _autoStartMenuItem.Click += (_, _) => SetAutoStartWithWindows(_autoStartMenuItem.Checked);

            _notifMenuItem = new System.Windows.Forms.ToolStripMenuItem("Chat & File Notifications")
            {
                Checked = Settings.NotificationsEnabled,
                CheckOnClick = true
            };
            _notifMenuItem.Click += (_, _) => SetNotificationsEnabled(_notifMenuItem.Checked);

            var exitItem = new System.Windows.Forms.ToolStripMenuItem("Exit SanDen");
            exitItem.Click += (_, _) => _onExitRequested();

            menu.Items.Add(openItem);
            menu.Items.Add(syncItem);
            menu.Items.Add(new System.Windows.Forms.ToolStripSeparator());
            menu.Items.Add(_bgMenuItem);
            menu.Items.Add(_autoStartMenuItem);
            menu.Items.Add(_notifMenuItem);
            menu.Items.Add(new System.Windows.Forms.ToolStripSeparator());
            menu.Items.Add(exitItem);

            _notifyIcon = new System.Windows.Forms.NotifyIcon
            {
                Icon = icon,
                Text = "SanDen Continuity Hub • Background Wi-Fi Sync",
                Visible = true,
                ContextMenuStrip = menu
            };

            _notifyIcon.DoubleClick += (_, _) => _onRestoreChat(null, null);
            _notifyIcon.BalloonTipClicked += (_, _) => _onRestoreChat(_lastNotifChannel, _lastNotifTargetPeerId);
        }
        catch
        {
            // Headless/non-interactive session: keep running cleanly without tray UI
        }
    }

    public void UpdateTrayTooltip(int peerCount)
    {
        if (_notifyIcon == null) return;
        try
        {
            var text = peerCount > 0
                ? $"SanDen Hub • {peerCount} device{(peerCount == 1 ? "" : "s")} connected"
                : "SanDen Hub • Listening on Wi-Fi";
            _notifyIcon.Text = text.Length > 63 ? text[..63] : text;
        }
        catch { }
    }

    public void SetBackgroundTrayEnabled(bool enabled)
    {
        Settings.BackgroundTrayEnabled = enabled;
        if (_bgMenuItem != null) _bgMenuItem.Checked = enabled;
        SaveSettings();
        _onSettingsChanged?.Invoke(Settings);
    }

    public void SetNotificationsEnabled(bool enabled)
    {
        Settings.NotificationsEnabled = enabled;
        if (_notifMenuItem != null) _notifMenuItem.Checked = enabled;
        SaveSettings();
        _onSettingsChanged?.Invoke(Settings);
    }

    public bool SetAutoStartWithWindows(bool enabled)
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(RunRegKeyPath, writable: true)
                ?? Registry.CurrentUser.CreateSubKey(RunRegKeyPath, writable: true);

            if (enabled)
            {
                var exePath = Environment.ProcessPath ?? Process.GetCurrentProcess().MainModule?.FileName ?? "";
                if (!string.IsNullOrWhiteSpace(exePath) && exePath.EndsWith(".exe", StringComparison.OrdinalIgnoreCase))
                {
                    key?.SetValue(RunValueName, $"\"{exePath}\" --background");
                }
            }
            else
            {
                key?.DeleteValue(RunValueName, throwOnMissingValue: false);
            }
            Settings.AutoStartWithWindows = IsAutoStartRegistered();
        }
        catch
        {
            Settings.AutoStartWithWindows = false;
        }

        if (_autoStartMenuItem != null) _autoStartMenuItem.Checked = Settings.AutoStartWithWindows;
        SaveSettings();
        _onSettingsChanged?.Invoke(Settings);
        return Settings.AutoStartWithWindows;
    }

    public static bool IsAutoStartRegistered()
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(RunRegKeyPath, writable: false);
            var val = key?.GetValue(RunValueName) as string;
            return !string.IsNullOrWhiteSpace(val);
        }
        catch
        {
            return false;
        }
    }

    public void ShowMinimizeToTrayHintOnce()
    {
        if (_notifyIcon == null || _shownMinimizeHint) return;
        _shownMinimizeHint = true;
        try
        {
            _lastNotifChannel = null;
            _lastNotifTargetPeerId = null;
            _notifyIcon.ShowBalloonTip(
                3500,
                "SanDen Running in Background",
                "Wi-Fi Auto-Sync & incoming message alerts remain active. Double-click tray icon to reopen.",
                System.Windows.Forms.ToolTipIcon.Info);
        }
        catch { }
    }

    public void ShowIncomingMessageToast(SyncMessageViewModel msg)
    {
        if (_notifyIcon == null || !Settings.NotificationsEnabled) return;
        try
        {
            _lastNotifChannel = msg.Channel;
            _lastNotifTargetPeerId = msg.TargetPeerId;

            var scope = string.IsNullOrWhiteSpace(msg.TargetPeerId) ? $"#{msg.Channel}" : "🔒 Private";
            var title = $"{msg.Sender} • {scope}";
            string body;
            if (msg.Type.Equals("FILE", StringComparison.OrdinalIgnoreCase))
            {
                var lower = (msg.FileName ?? "").ToLowerInvariant();
                bool isAudio = lower.EndsWith(".mp3") || lower.EndsWith(".m4a") || lower.EndsWith(".wav") || lower.EndsWith(".ogg") || lower.EndsWith(".aac");
                body = msg.IsVideoFile ? $"🎬 Video: {msg.FileName}"
                    : msg.IsImageFile ? $"🖼️ Photo: {msg.FileName}"
                    : isAudio ? $"🎵 Audio: {msg.FileName}"
                    : $"📎 File: {msg.FileName}";
            }
            else if (msg.Type.Equals("CLIPBOARD", StringComparison.OrdinalIgnoreCase))
            {
                body = $"📋 {msg.TextContent}";
            }
            else
            {
                body = string.IsNullOrWhiteSpace(msg.TextContent) ? "New message" : msg.TextContent;
            }

            if (body.Length > 180) body = body[..177] + "...";
            _notifyIcon.ShowBalloonTip(5000, title, body, System.Windows.Forms.ToolTipIcon.Info);
        }
        catch { }
    }

    public void Dispose()
    {
        try
        {
            if (_notifyIcon != null)
            {
                _notifyIcon.Visible = false;
                _notifyIcon.Dispose();
                _notifyIcon = null;
            }
        }
        catch { }
    }
}
