using System.IO;
using System.Windows;
using System.Windows.Threading;
using Microsoft.Win32;
using PhotoBackup.Core;

namespace PhotoBackup.Pc;

public partial class MainWindow : Window
{
    readonly AppServices _services;
    readonly DispatcherTimer _pinTimer;

    public MainWindow(AppServices services)
    {
        InitializeComponent();
        _services = services;

        _pinTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(500) };
        _pinTimer.Tick += (_, _) =>
        {
            _services.Pairing.ExpireIfDue();
            RefreshPin();
        };

        // 아래 이벤트는 통신 스레드에서 오므로 화면 스레드로 넘긴다(기다리지 않음).
        _services.Pairing.StateChanged += OnPairingStateChanged;
        _services.Pairing.DeviceRegistered += OnDeviceRegistered;
        _services.Devices.Changed += OnDevicesChanged;
        _services.Storage.FileReceived += OnFileReceived;
        Closed += (_, _) =>
        {
            _pinTimer.Stop();
            _services.Pairing.StateChanged -= OnPairingStateChanged;
            _services.Pairing.DeviceRegistered -= OnDeviceRegistered;
            _services.Devices.Changed -= OnDevicesChanged;
            _services.Storage.FileReceived -= OnFileReceived;
        };

        PcNameText.Text = $"PC 이름: {_services.Settings.ServerName}";
        var addresses = NetworkRules.GetLocalAddresses();
        AddressText.Text = addresses.Count > 0
            ? $"이 PC의 주소: {string.Join(", ", addresses)}"
            : "이 PC의 주소: 공유기에 연결된 네트워크를 찾지 못했습니다.";
        VersionText.Text = $"버전 {_services.Version}";
        CurrentVersionText.Text = $"현재 버전 {_services.Version}";

        AutoStartCheck.IsChecked = _services.Settings.AutoStart == true;
        AutoStartCheck.IsEnabled = AutoStart.Available;

        RefreshSaveLocation();
        RefreshDevices();
        RefreshPin();
    }

    // ---------- 프로그램 업데이트 ----------

    UpdateInfo? _update;
    CancellationTokenSource? _updateCts;

    void ShowUpdateStatus(string text, string brush)
    {
        UpdateStatusText.Text = text;
        UpdateStatusText.Foreground = (System.Windows.Media.Brush)FindResource(brush);
        UpdateStatusText.Visibility = Visibility.Visible;
    }

    async void CheckUpdateButton_Click(object sender, RoutedEventArgs e)
    {
        CheckUpdateButton.IsEnabled = false;
        UpdateButton.IsEnabled = false;
        ShowUpdateStatus("최신 정보를 가져오는 중…", "MutedBrush");
        // 릴리스 노트는 새 버전을 찾았을 때만 채워 보인다(받는 중·실패해도 그대로 둔다).
        UpdateNotesPanel.Children.Clear();
        UpdateNotesPanel.Visibility = Visibility.Collapsed;
        try
        {
            _update = await Updater.CheckAsync();
            if (!Updater.IsNewer(_update.Version, _services.Version))
                ShowUpdateStatus($"최신 버전입니다. (GitHub 최신 {_update.Version})", "SuccessBrush");
            else if (_update.Exe is null)
                ShowUpdateStatus($"새 버전 {_update.Version}이 있지만 PC 프로그램 파일이 아직 올라오지 않았습니다.", "WarningBrush");
            else
            {
                ShowUpdateStatus($"새 버전 {_update.Version}이 있습니다.", "AccentBrush");
                ReleaseNotesView.Fill(UpdateNotesPanel, _update.Notes);
                UpdateButton.IsEnabled = true;
            }
        }
        catch (UpdateException ex)
        {
            ShowUpdateStatus(ex.Message, "WarningBrush");
        }
        catch (Exception ex)
        {
            ShowUpdateStatus($"최신 정보를 가져오지 못했습니다. ({ex.Message})", "WarningBrush");
        }
        finally
        {
            CheckUpdateButton.IsEnabled = true;
        }
    }

    async void UpdateButton_Click(object sender, RoutedEventArgs e)
    {
        if (_update?.Exe is not { } asset)
            return;
        if (!Updater.CanSelfUpdate)
        {
            ShowUpdateStatus("개발용으로 실행 중이라 자동 업데이트할 수 없습니다. GitHub에서 새 파일을 받아 바꿔 주세요.", "WarningBrush");
            return;
        }
        var answer = MessageBox.Show(this,
            $"버전 {_update.Version}으로 업데이트할까요?\n\n프로그램이 잠시 꺼졌다 다시 켜집니다. 백업 중인 휴대폰은 연결이 잠깐 끊기며, 보내던 파일은 다음 백업 때 이어서 받습니다.",
            "프로그램 업데이트", MessageBoxButton.YesNo, MessageBoxImage.Question, MessageBoxResult.No);
        if (answer != MessageBoxResult.Yes)
            return;

        CheckUpdateButton.IsEnabled = false;
        UpdateButton.IsEnabled = false;
        UpdateProgress.Value = 0;
        UpdateProgress.Visibility = Visibility.Visible;
        ShowUpdateStatus("받는 중…", "MutedBrush");
        _updateCts = new CancellationTokenSource();
        var progress = new Progress<(long Received, long Total)>(p =>
        {
            UpdateProgress.Value = p.Total > 0 ? 100.0 * p.Received / p.Total : 0;
            ShowUpdateStatus($"받는 중… {p.Received / (1024 * 1024)} / {Math.Max(p.Total, 0) / (1024 * 1024)} MB", "MutedBrush");
        });
        try
        {
            await Updater.DownloadAndSwapAsync(asset, progress, _updateCts.Token);
            ShowUpdateStatus("새 버전을 시작합니다…", "SuccessBrush");
            ((App)Application.Current).ExitForUpdate();
        }
        catch (Exception ex)
        {
            UpdateProgress.Visibility = Visibility.Collapsed;
            ShowUpdateStatus(ex is UpdateException ? ex.Message : $"업데이트하지 못했습니다. ({ex.Message})", "WarningBrush");
            CheckUpdateButton.IsEnabled = true;
            UpdateButton.IsEnabled = true;
        }
    }

    // ---------- 기기 이름 변경·등록 해제 ----------

    async void RenameDeviceButton_Click(object sender, RoutedEventArgs e)
    {
        if ((sender as FrameworkElement)?.Tag is not string id || _services.Devices.Find(id) is not { } device)
            return;
        var name = TextPrompt.Ask(this, "기기 이름 변경",
            $"'{device.Name}'의 새 이름을 입력하세요.\n지금 저장 위치의 기기 폴더 이름도 함께 바뀝니다. 휴대폰 앱에는 다음 연결 때 반영됩니다.",
            device.Name, DeviceNameRules.MaxLength);
        if (name is null)
            return;
        try
        {
            var r = await _services.Manager.RenameAsync(id, name);
            if (r.Code == RenameResultCode.Success)
                ShowPairMessage($"기기 이름을 '{r.Device?.Name}'(으)로 바꿨습니다.", success: true);
            else
                MessageBox.Show(this, r.Message, Title, MessageBoxButton.OK, MessageBoxImage.Warning);
        }
        catch (Exception ex)
        {
            MessageBox.Show(this, $"이름을 바꾸는 중 문제가 생겼습니다.\n\n{ex.Message}", Title, MessageBoxButton.OK, MessageBoxImage.Warning);
        }
        RefreshDevices();
    }

    async void RemoveDeviceButton_Click(object sender, RoutedEventArgs e)
    {
        if ((sender as FrameworkElement)?.Tag is not string id || _services.Devices.Find(id) is not { } device)
            return;
        var answer = MessageBox.Show(this,
            $"'{device.Name}'의 등록을 해제할까요?\n\n이 휴대폰은 더 이상 이 PC로 백업할 수 없고, 다시 하려면 새로 등록해야 합니다.\n" +
            "PC에 백업된 파일과 백업 기록은 그대로 남습니다. 같은 이름으로 다시 등록하면 기록을 이어서 씁니다.",
            Title, MessageBoxButton.YesNo, MessageBoxImage.Question, MessageBoxResult.No);
        if (answer != MessageBoxResult.Yes)
            return;
        try
        {
            if (await _services.Manager.UnregisterAsync(id))
                ShowPairMessage($"'{device.Name}'의 등록을 해제했습니다.", success: true);
        }
        catch (Exception ex)
        {
            MessageBox.Show(this, $"등록을 해제하지 못했습니다.\n\n{ex.Message}", Title, MessageBoxButton.OK, MessageBoxImage.Warning);
        }
        RefreshDevices();
    }

    // ---------- 설정 ----------

    void AutoStartCheck_Click(object sender, RoutedEventArgs e)
    {
        var on = AutoStartCheck.IsChecked == true;
        if (!AutoStart.Apply(on))
        {
            AutoStartCheck.IsChecked = !on;
            MessageBox.Show(this, "윈도우 자동 실행 설정을 바꾸지 못했습니다.", Title, MessageBoxButton.OK, MessageBoxImage.Warning);
            return;
        }
        _services.Settings.SetAutoStart(on);
    }

    async void AdvancedExpander_Expanded(object sender, RoutedEventArgs e) => await RefreshRecordedLocationsAsync();

    async Task RefreshRecordedLocationsAsync()
    {
        var current = _services.Settings.SaveLocation;
        IReadOnlyList<(string Root, int Files, bool Reachable)> list;
        try
        {
            list = await _services.Manager.RecordedLocationsAsync();
        }
        catch (Exception ex)
        {
            ForgetMessage.Text = $"기록을 읽지 못했습니다. ({ex.Message})";
            ForgetMessage.Visibility = Visibility.Visible;
            return;
        }
        RecordedLocationBox.ItemsSource = list.Select(l => new LocationRow(l.Root,
            $"{l.Root} · 파일 {l.Files:N0}개" +
            (current is not null && string.Equals(Path.GetFullPath(current).TrimEnd('\\'), l.Root.TrimEnd('\\'), StringComparison.OrdinalIgnoreCase) ? " · 지금 저장 위치" : "") +
            (l.Reachable ? "" : " · 지금 연결되지 않음"))).ToList();
        RecordedLocationBox.SelectedIndex = list.Count > 0 ? 0 : -1;
        ForgetLocationButton.IsEnabled = list.Count > 0;
    }

    async void ForgetLocationButton_Click(object sender, RoutedEventArgs e)
    {
        if (RecordedLocationBox.SelectedItem is not LocationRow row)
            return;
        var current = _services.Settings.SaveLocation;
        var isCurrent = current is not null &&
            string.Equals(Path.GetFullPath(current).TrimEnd('\\'), row.Root.TrimEnd('\\'), StringComparison.OrdinalIgnoreCase);
        var answer = MessageBox.Show(this,
            $"'{row.Root}'의 백업 기록을 지울까요?\n\n" +
            "• 이 위치의 파일은 지우지 않습니다. 기록만 지웁니다.\n" +
            "• 이후 전체 백업은 다른 저장 위치에 없는 파일을 지금 저장 위치에 다시 백업합니다.\n" +
            "• PC에서 지운 파일의 기록은 그대로 유지됩니다.\n" +
            (isCurrent ? "• 지금 저장 위치이므로, 다음 백업 때 폴더를 다시 검사해 기록을 새로 만듭니다.\n" : "") +
            "\n이 작업은 되돌릴 수 없습니다.",
            Title, MessageBoxButton.YesNo, MessageBoxImage.Warning, MessageBoxResult.No);
        if (answer != MessageBoxResult.Yes)
            return;
        try
        {
            await _services.Manager.ForgetLocationAsync(row.Root);
            ForgetMessage.Text = $"'{row.Root}'의 백업 기록을 지웠습니다. 파일은 그대로 있습니다.";
            ForgetMessage.Foreground = (System.Windows.Media.Brush)FindResource("SuccessBrush");
        }
        catch (Exception ex)
        {
            ForgetMessage.Text = $"기록을 지우지 못했습니다. ({ex.Message})";
            ForgetMessage.Foreground = (System.Windows.Media.Brush)FindResource("WarningBrush");
        }
        ForgetMessage.Visibility = Visibility.Visible;
        await RefreshRecordedLocationsAsync();
    }

    sealed record LocationRow(string Root, string Text);

    void OnPairingStateChanged(object? sender, EventArgs e) => Dispatcher.BeginInvoke(RefreshPin);
    void OnDevicesChanged(object? sender, EventArgs e) => Dispatcher.BeginInvoke(RefreshDevices);

    int _savedThisSession;

    void OnFileReceived(object? sender, FileReceivedEventArgs e) => Dispatcher.BeginInvoke(() =>
    {
        if (e.Outcome == StoreOutcome.Saved)
            _savedThisSession++;
        var what = e.Outcome switch { StoreOutcome.Saved => "저장", StoreOutcome.Deleted => "PC에서 지운 파일이라 받지 않음", _ => "이미 있음" };
        LastReceivedText.Text =
            $"최근 수신 {e.At.ToLocalTime():HH:mm:ss} · {e.DeviceName} · {Path.GetFileName(e.RelativePath)} ({what}) · 이번 실행 중 저장 {_savedThisSession}개";
        LastReceivedText.Visibility = Visibility.Visible;
    });

    void OnDeviceRegistered(object? sender, RegisteredDevice device) =>
        Dispatcher.BeginInvoke(() => ShowPairMessage($"'{device.Name}' 기기를 등록했습니다.", success: true));

    void ChangeLocationButton_Click(object sender, RoutedEventArgs e)
    {
        var current = _services.Settings.SaveLocation;
        var dialog = new OpenFolderDialog
        {
            Title = "백업을 저장할 폴더를 선택하세요",
            Multiselect = false,
        };
        if (current is not null && Directory.Exists(current))
            dialog.InitialDirectory = current;

        if (dialog.ShowDialog(this) != true)
            return;

        try
        {
            _services.Settings.SetSaveLocation(dialog.FolderName);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            MessageBox.Show(this, $"저장 위치를 바꾸지 못했습니다.\n\n{ex.Message}", Title,
                MessageBoxButton.OK, MessageBoxImage.Warning);
        }
        RefreshSaveLocation();
    }

    void AddDeviceButton_Click(object sender, RoutedEventArgs e)
    {
        PairMessage.Visibility = Visibility.Collapsed;
        _services.Pairing.Start();
        RefreshPin();
    }

    void CancelPinButton_Click(object sender, RoutedEventArgs e) => _services.Pairing.Cancel();

    /// <summary>저장 위치를 탐색기로 연다(보기만 한다).</summary>
    void OpenLocationButton_Click(object sender, RoutedEventArgs e)
    {
        var location = _services.Settings.SaveLocation;
        if (location is null || !Directory.Exists(location))
        {
            MessageBox.Show(this,
                location is null ? "저장 위치가 지정되지 않았습니다." : "저장 위치에 접근할 수 없습니다. 외장 드라이브라면 연결되어 있는지 확인하세요.",
                Title, MessageBoxButton.OK, MessageBoxImage.Information);
            return;
        }
        try
        {
            System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo("explorer.exe", $"\"{location}\"") { UseShellExecute = true });
        }
        catch (Exception ex)
        {
            MessageBox.Show(this, $"폴더를 열지 못했습니다.\n\n{ex.Message}", Title, MessageBoxButton.OK, MessageBoxImage.Warning);
        }
    }

    void RefreshSaveLocation()
    {
        var location = _services.Settings.SaveLocation;
        SaveLocationBox.Text = location ?? "(지정되지 않음)";
        OpenLocationButton.IsEnabled = location is not null;

        if (location is null)
        {
            SaveLocationWarning.Text = "저장 위치를 지정해야 백업할 수 있습니다.";
            SaveLocationWarning.Visibility = Visibility.Visible;
        }
        else if (!Directory.Exists(location))
        {
            SaveLocationWarning.Text = "저장 위치에 접근할 수 없습니다. 외장 드라이브라면 연결되어 있는지 확인하세요.";
            SaveLocationWarning.Visibility = Visibility.Visible;
        }
        else
        {
            SaveLocationWarning.Visibility = Visibility.Collapsed;
        }
    }

    void RefreshDevices()
    {
        var items = _services.Devices.List()
            .Select(d => new DeviceRow(d.Id, d.Name, d.RegisteredAt.ToLocalTime().ToString("yyyy-MM-dd HH:mm")))
            .ToList();
        DeviceList.ItemsSource = items;
        HeroDeviceCount.Text = items.Count.ToString();
        DeviceList.Visibility = items.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        NoDevicesText.Visibility = items.Count > 0 ? Visibility.Collapsed : Visibility.Visible;
    }

    void RefreshPin()
    {
        var session = _services.Pairing.Current;
        if (session is null)
        {
            _pinTimer.Stop();
            PinPanel.Visibility = Visibility.Collapsed;
            AddDeviceButton.IsEnabled = true;

            switch (_services.Pairing.LastCloseReason)
            {
                case PairingCloseReason.Expired:
                    ShowPairMessage("PIN 유효 시간(3분)이 지났습니다. 다시 '기기 추가'를 눌러 주세요.", success: false);
                    break;
                case PairingCloseReason.TooManyAttempts:
                    ShowPairMessage($"PIN을 {PairingService.MaxAttempts}번 틀려 취소했습니다. 다시 '기기 추가'를 눌러 주세요.", success: false);
                    break;
            }
            return;
        }

        var left = session.ExpiresAt - _services.Time.GetUtcNow();
        if (left < TimeSpan.Zero)
            left = TimeSpan.Zero;

        PinText.Text = $"{session.Pin[..3]} {session.Pin[3..]}";
        PinInfoText.Text = $"남은 시간 {(int)left.TotalMinutes}:{left.Seconds:D2} · 남은 시도 {session.RemainingAttempts}회";
        PinPanel.Visibility = Visibility.Visible;
        AddDeviceButton.IsEnabled = false;
        if (!_pinTimer.IsEnabled)
            _pinTimer.Start();
    }

    void ShowPairMessage(string text, bool success)
    {
        PairMessage.Text = text;
        PairMessage.Foreground = (System.Windows.Media.Brush)FindResource(success ? "SuccessBrush" : "WarningBrush");
        PairMessage.Visibility = Visibility.Visible;
        // 오래된 안내가 남아 다른 일의 결과처럼 보이지 않게 잠시 뒤 숨긴다.
        _pairMessageTimer ??= CreatePairMessageTimer();
        _pairMessageTimer.Stop();
        _pairMessageTimer.Start();
    }

    System.Windows.Threading.DispatcherTimer? _pairMessageTimer;

    System.Windows.Threading.DispatcherTimer CreatePairMessageTimer()
    {
        var t = new System.Windows.Threading.DispatcherTimer { Interval = TimeSpan.FromSeconds(15) };
        t.Tick += (_, _) =>
        {
            t.Stop();
            PairMessage.Visibility = Visibility.Collapsed;
        };
        return t;
    }

    public sealed record DeviceRow(string Id, string Name, string RegisteredText);
}
