using System.Globalization;
using System.Security.Cryptography;
using System.Text;

namespace PhotoBackup.Core;

public enum PairResultCode { Success, PairingClosed, PinExpired, WrongPin, TooManyAttempts, InvalidName, NameTaken }

public sealed record PairResult(
    PairResultCode Code,
    string Message,
    int? RemainingAttempts = null,
    RegisteredDevice? Device = null,
    string? Token = null);

public enum PairingCloseReason { Cancelled, Expired, Registered, TooManyAttempts }

public sealed record PairingSnapshot(string Pin, DateTimeOffset ExpiresAt, int RemainingAttempts);

/// <summary>
/// 처음 연결할 때 쓰는 일회용 6자리 PIN.
/// 3분 뒤 만료, 5번 틀리면 폐기, 등록에 성공하면 바로 폐기.
/// </summary>
public sealed class PairingService
{
    public static readonly TimeSpan PinLifetime = TimeSpan.FromMinutes(3);
    public const int MaxAttempts = 5;

    readonly DeviceRegistry _devices;
    readonly TimeProvider _time;
    readonly object _lock = new();
    PairingSnapshot? _session;
    PairingCloseReason? _lastCloseReason;

    public PairingService(DeviceRegistry devices, TimeProvider time)
    {
        _devices = devices;
        _time = time;
    }

    /// <summary>PIN 표시·취소·시도 횟수 변경 시. 서버 스레드에서 올 수 있다.</summary>
    public event EventHandler? StateChanged;

    /// <summary>기기 등록에 성공했을 때. 서버 스레드에서 올 수 있다.</summary>
    public event EventHandler<RegisteredDevice>? DeviceRegistered;

    public PairingSnapshot? Current { get { lock (_lock) return _session; } }

    public PairingCloseReason? LastCloseReason { get { lock (_lock) return _lastCloseReason; } }

    public bool IsOpen
    {
        get { lock (_lock) return _session is not null && _time.GetUtcNow() < _session.ExpiresAt; }
    }

    public PairingSnapshot Start()
    {
        PairingSnapshot session;
        lock (_lock)
        {
            var pin = RandomNumberGenerator.GetInt32(0, 1_000_000).ToString("D6", CultureInfo.InvariantCulture);
            session = new PairingSnapshot(pin, _time.GetUtcNow() + PinLifetime, MaxAttempts);
            _session = session;
            _lastCloseReason = null;
        }
        RaiseStateChanged();
        return session;
    }

    public void Cancel() => CloseIf(_ => true, PairingCloseReason.Cancelled);

    /// <summary>화면의 타이머가 주기적으로 부른다.</summary>
    public void ExpireIfDue() => CloseIf(s => _time.GetUtcNow() >= s.ExpiresAt, PairingCloseReason.Expired);

    public PairResult TryPair(string? pin, string? deviceName)
    {
        PairResult result;
        var stateChanged = false;

        lock (_lock)
        {
            var session = _session;
            if (session is null)
                return new(PairResultCode.PairingClosed, "PC 프로그램에서 '기기 추가'를 눌러 PIN을 먼저 표시해 주세요.");

            if (_time.GetUtcNow() >= session.ExpiresAt)
            {
                CloseLocked(PairingCloseReason.Expired);
                stateChanged = true;
                result = new(PairResultCode.PinExpired, "PIN 유효 시간(3분)이 지났습니다. PC에서 새 PIN을 받아 주세요.");
            }
            else if (!PinMatches(pin, session.Pin))
            {
                // 이름 검사보다 PIN 검사를 먼저 해서, PIN을 모르는 사람에게 등록된 이름이 드러나지 않게 한다.
                var remaining = session.RemainingAttempts - 1;
                stateChanged = true;
                if (remaining <= 0)
                {
                    CloseLocked(PairingCloseReason.TooManyAttempts);
                    result = new(PairResultCode.TooManyAttempts,
                        $"PIN을 {MaxAttempts}번 틀려 PIN이 취소되었습니다. PC에서 새 PIN을 받아 주세요.", 0);
                }
                else
                {
                    _session = session with { RemainingAttempts = remaining };
                    result = new(PairResultCode.WrongPin, $"PIN이 맞지 않습니다. 남은 시도: {remaining}회", remaining);
                }
            }
            else if (!DeviceNameRules.TryNormalize(deviceName, out var name, out var error))
            {
                // PIN은 맞았으므로 PIN을 유지하고 이름만 다시 입력받는다.
                result = new(PairResultCode.InvalidName, error);
            }
            else if (_devices.TryAdd(name) is not { } added)
            {
                result = new(PairResultCode.NameTaken, $"'{name}' 이름은 이미 등록되어 있습니다. 다른 이름을 입력해 주세요.");
            }
            else
            {
                CloseLocked(PairingCloseReason.Registered);
                stateChanged = true;
                result = new(PairResultCode.Success, "등록되었습니다.", Device: added.Device, Token: added.Token);
            }
        }

        if (stateChanged)
            RaiseStateChanged();
        if (result.Code == PairResultCode.Success)
            DeviceRegistered?.Invoke(this, result.Device!);
        return result;
    }

    void CloseIf(Func<PairingSnapshot, bool> condition, PairingCloseReason reason)
    {
        bool closed;
        lock (_lock)
        {
            closed = _session is not null && condition(_session);
            if (closed)
                CloseLocked(reason);
        }
        if (closed)
            RaiseStateChanged();
    }

    void CloseLocked(PairingCloseReason reason)
    {
        _session = null;
        _lastCloseReason = reason;
    }

    void RaiseStateChanged() => StateChanged?.Invoke(this, EventArgs.Empty);

    static bool PinMatches(string? given, string expected)
    {
        if (given is null)
            return false;
        return CryptographicOperations.FixedTimeEquals(
            Encoding.UTF8.GetBytes(given.Trim()),
            Encoding.UTF8.GetBytes(expected));
    }
}
