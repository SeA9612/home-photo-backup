using System.Windows;
using PhotoBackup.Core;
using Forms = System.Windows.Forms;

namespace PhotoBackup.Pc;

/// <summary>
/// 창을 닫아도 트레이에서 계속 실행되어 휴대폰의 백업을 받는다. 트레이 메뉴의 '종료'로만 끝난다.
/// </summary>
public partial class App : Application
{
    const string Title = "사진 백업";
    const string ShowEventName = @"Local\PhotoBackup.Pc.Show";

    Mutex? _singleInstance;
    bool _ownsMutex;
    EventWaitHandle? _showEvent;
    AppServices? _services;
    Forms.NotifyIcon? _tray;
    bool _exiting;
    bool _trayHintShown;
    bool _confirmingExit;

    [System.Runtime.InteropServices.DllImport("user32.dll")]
    static extern bool AllowSetForegroundWindow(int processId);
    const int AnyProcess = -1;

    protected override async void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);

        // 업데이트로 새로 켜졌으면 이전 프로그램이 끝나기를 기다린다(이전 프로그램이 단일 실행 표시를 쥐고 있다).
        var afterUpdate = Updater.WaitForPrevious(e.Args);

        _singleInstance = new Mutex(true, @"Local\PhotoBackup.Pc.SingleInstance", out _ownsMutex);
        if (!_ownsMutex)
        {
            // 이미 실행 중이면 그 창을 앞으로 불러오고 끝낸다.
            if (EventWaitHandle.TryOpenExisting(ShowEventName, out var existing))
            {
                AllowSetForegroundWindow(AnyProcess); // 먼저 실행된 프로그램이 창을 앞으로 가져올 수 있게 허락한다.
                existing.Set();
                existing.Dispose();
            }
            else
            {
                MessageBox.Show("사진 백업 PC 프로그램이 이미 실행 중입니다.", Title, MessageBoxButton.OK, MessageBoxImage.Information);
            }
            Shutdown();
            return;
        }

        // 시작하는 동안 다시 실행해도 창을 불러올 수 있게 먼저 만든다(창이 아직 없으면 무시된다).
        StartShowListener();
        DispatcherUnhandledException += (_, args) =>
        {
            // 화면 처리 중 예상하지 못한 문제가 생겨도 트레이에서 백업 받기는 계속한다.
            args.Handled = true;
            try
            {
                MessageBox.Show($"예상하지 못한 문제가 생겼습니다. 프로그램은 계속 실행됩니다.\n\n{args.Exception.Message}",
                    Title, MessageBoxButton.OK, MessageBoxImage.Warning);
            }
            catch (Exception) { }
        };

        try
        {
            _services = await AppServices.StartAsync(DataPaths.Default());
        }
        catch (Exception ex)
        {
            // 업데이트한 새 버전이 시작하지 못하면 이전 버전으로 되돌려 다시 켠다.
            // (되돌린 이전 버전은 이 프로그램이 끝나기를 기다렸다 시작하므로, 안내를 먼저 보이고 되돌린 뒤 바로 끝낸다.)
            if (afterUpdate)
            {
                MessageBox.Show($"새 버전을 시작하지 못해 이전 버전으로 되돌립니다.\n\n{ex.Message}", Title, MessageBoxButton.OK, MessageBoxImage.Warning);
                if (Updater.RollBackFailedUpdate())
                {
                    Shutdown(1);
                    return;
                }
            }
            var message = AppServices.IsPortInUse(ex)
                ? $"통신 포트({DiscoveryResponder.DefaultPort}, {BackupServer.DefaultPort})를 다른 프로그램이 사용 중이라 시작할 수 없습니다."
                : $"프로그램을 시작하지 못했습니다.\n\n{ex.Message}";
            MessageBox.Show(message, Title, MessageBoxButton.OK, MessageBoxImage.Error);
            Shutdown(1);
            return;
        }

        // 정상으로 시작했으니 업데이트 뒤 남은 지난 실행 파일과 받다 만 임시 파일을 지운다.
        Updater.CleanupAfterStart();

        // 처음 실행하면 '윈도우 시작 시 자동 실행'을 켠다(설정에서 끌 수 있음). 켜 둔 경우 실행 파일 위치를 최신으로 맞춘다.
        if (AutoStart.Available)
        {
            if (_services.Settings.AutoStart is null)
                _services.Settings.SetAutoStart(true);
            AutoStart.Apply(_services.Settings.AutoStart == true);
        }

        CreateTray();

        var window = new MainWindow(_services);
        MainWindow = window;
        window.Closing += (_, args) =>
        {
            if (_exiting)
                return;
            // 창을 닫아도 프로그램은 트레이에서 계속 백업을 받는다.
            args.Cancel = true;
            window.Hide();
            if (!_trayHintShown && _tray is not null)
            {
                _trayHintShown = true;
                _tray.ShowBalloonTip(5000, Title, "창을 닫아도 트레이에서 계속 실행되며 휴대폰의 백업을 받습니다. 끝내려면 트레이 아이콘을 오른쪽 클릭해 '종료'를 누르세요.", Forms.ToolTipIcon.Info);
            }
        };

        var startHidden = e.Args.Contains(AutoStart.TrayArgument, StringComparer.OrdinalIgnoreCase);
        if (!startHidden)
            window.Show();
    }

    void CreateTray()
    {
        var menu = new Forms.ContextMenuStrip();
        menu.Items.Add("열기", null, (_, _) => ShowMainWindow());
        menu.Items.Add(new Forms.ToolStripSeparator());
        menu.Items.Add("종료", null, (_, _) => ConfirmExit());

        System.Drawing.Icon icon;
        try
        {
            // 트레이 크기(보통 16px, 화면 배율에 따라 더 큼)에 맞는 그림을 아이콘 파일에서 고른다.
            using var stream = GetResourceStream(new Uri("pack://application:,,,/AppIcon.ico")).Stream;
            icon = new System.Drawing.Icon(stream, Forms.SystemInformation.SmallIconSize);
        }
        catch (Exception)
        {
            icon = System.Drawing.SystemIcons.Application;
        }

        _tray = new Forms.NotifyIcon
        {
            Icon = icon,
            Text = "사진 백업 (PC) · 실행 중",
            ContextMenuStrip = menu,
            Visible = true,
        };
        _tray.DoubleClick += (_, _) => ShowMainWindow();
    }

    /// <summary>두 번째로 실행하면 이미 실행 중인 창을 앞으로 불러온다.</summary>
    void StartShowListener()
    {
        _showEvent = new EventWaitHandle(false, EventResetMode.AutoReset, ShowEventName);
        var handle = _showEvent;
        var thread = new Thread(() =>
        {
            try
            {
                while (handle.WaitOne())
                {
                    if (_exiting)
                        return;
                    Dispatcher.BeginInvoke(ShowMainWindow);
                }
            }
            catch (ObjectDisposedException) { }
        })
        { IsBackground = true, Name = "show-window" };
        thread.Start();
    }

    void ShowMainWindow()
    {
        if (MainWindow is not { } w)
            return;
        w.Show();
        if (w.WindowState == WindowState.Minimized)
            w.WindowState = WindowState.Normal;
        w.Activate();
    }

    void ConfirmExit()
    {
        if (_confirmingExit)
            return; // 확인 창이 이미 떠 있다.
        _confirmingExit = true;
        MessageBoxResult answer;
        try
        {
            ShowMainWindow();
            answer = MessageBox.Show(MainWindow!,
                "프로그램을 끝내면 휴대폰에서 이 PC로 백업할 수 없습니다.\n보내는 중이던 파일은 다음에 이어서 받습니다.\n\n끝낼까요?",
                Title, MessageBoxButton.YesNo, MessageBoxImage.Question, MessageBoxResult.No);
        }
        finally
        {
            _confirmingExit = false;
        }
        if (answer != MessageBoxResult.Yes)
            return;
        _exiting = true;
        MainWindow?.Close();
        Shutdown();
    }

    /// <summary>업데이트한 새 프로그램을 켠 뒤 지금 프로그램을 끝낸다(확인 없이).</summary>
    public void ExitForUpdate()
    {
        _exiting = true;
        MainWindow?.Close();
        Shutdown();
    }

    protected override void OnExit(ExitEventArgs e)
    {
        _exiting = true;
        if (_tray is not null)
        {
            _tray.Visible = false;
            _tray.Dispose();
        }
        if (_services is not null)
        {
            // 화면 스레드를 막은 채 기다리므로, 정리 작업은 다른 스레드에서 돌린다.
            try
            {
                Task.Run(() => _services.DisposeAsync().AsTask()).Wait(TimeSpan.FromSeconds(8));
            }
            catch (Exception) { } // 정리하다 실패해도 나머지 정리는 마친다.
        }
        _showEvent?.Set(); // 대기 스레드를 깨워 끝내게 한다.
        _showEvent?.Dispose();
        if (_ownsMutex)
            _singleInstance?.ReleaseMutex();
        _singleInstance?.Dispose();
        base.OnExit(e);
    }
}
