using System.IO;
using System.Runtime.InteropServices;
using System.Windows;

namespace SanDen.Desktop;

public partial class App : Application
{
    public static bool StartInBackground { get; private set; }

    [DllImport("shell32.dll", SetLastError = true)]
    private static extern int SetCurrentProcessExplicitAppUserModelID([MarshalAs(UnmanagedType.LPWStr)] string AppID);

    protected override void OnStartup(StartupEventArgs e)
    {
        StartInBackground = e.Args.Any(a =>
            a.Equals("--background", StringComparison.OrdinalIgnoreCase) ||
            a.Equals("--minimized", StringComparison.OrdinalIgnoreCase));
        // FIX (W-L1): crash logs are appended (history kept, size-capped) and a UI exception
        // no longer kills the whole app.
        DispatcherUnhandledException += (_, args) =>
        {
            AppendCrashLog("crash.log", args.Exception.ToString());
            args.Handled = true;
        };

        AppDomain.CurrentDomain.UnhandledException += (_, args) =>
        {
            AppendCrashLog("crash_domain.log", args.ExceptionObject?.ToString() ?? "Unknown");
        };

        TaskScheduler.UnobservedTaskException += (_, args) =>
        {
            args.SetObserved();
            // Cancelled / aborted network reads are normal during shutdown and timeouts — don't log them.
            bool benign = args.Exception.Flatten().InnerExceptions.All(e =>
                e is OperationCanceledException or ObjectDisposedException or System.IO.IOException or
                    System.Net.Sockets.SocketException or System.Net.Http.HttpRequestException);
            if (!benign) AppendCrashLog("crash_tasks.log", args.Exception.ToString());
        };

        try
        {
            _ = SetCurrentProcessExplicitAppUserModelID("SanStudio.SanDen.NativeHub.2");
        }
        catch
        {
            // Ignore on older shells
        }

        base.OnStartup(e);
    }

    private static readonly object CrashLogLock = new();

    private static void AppendCrashLog(string fileName, string text)
    {
        try
        {
            lock (CrashLogLock)
            {
                var logDir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "SanDen");
                Directory.CreateDirectory(logDir);
                var path = Path.Combine(logDir, fileName);
                if (File.Exists(path) && new FileInfo(path).Length > 1024 * 1024)
                {
                    File.Move(path, path + ".old", overwrite: true);
                }
                File.AppendAllText(path, $"===== {DateTime.Now:yyyy-MM-dd HH:mm:ss} =====\r\n{text}\r\n\r\n");
            }
        }
        catch { }
    }
}
