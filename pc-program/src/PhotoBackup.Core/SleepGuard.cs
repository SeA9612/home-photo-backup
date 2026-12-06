using System.Runtime.InteropServices;

namespace PhotoBackup.Core;

/// <summary>
/// 휴대폰이 파일을 보내는 동안에만 PC가 절전 모드로 들어가지 않게 한다.
/// 화면 끄기나 사용자가 직접 누르는 절전은 막지 않고, '일정 시간 사용하지 않으면 절전'만 미룬다.
/// 전송이 끝나고 2분이 지나면 원래대로 돌아간다.
/// </summary>
public sealed class SleepGuard : IDisposable
{
    static readonly TimeSpan Linger = TimeSpan.FromMinutes(2);

    readonly TimeProvider _time;
    readonly Timer _timer;
    readonly object _lock = new();
    int _active;
    DateTimeOffset _lastActivity = DateTimeOffset.MinValue;

    public SleepGuard(TimeProvider time)
    {
        _time = time;
        _timer = new Timer(_ => Tick(), null, TimeSpan.Zero, TimeSpan.FromSeconds(30));
    }

    /// <summary>지금 절전을 막고 있는지(화면 표시·시험용).</summary>
    public bool IsPreventingSleep
    {
        get
        {
            lock (_lock)
                return _active > 0 || _time.GetUtcNow() - _lastActivity < Linger;
        }
    }

    /// <summary>요청 하나가 진행되는 동안 절전을 막는다. 끝나면 Dispose.</summary>
    public IDisposable Hold()
    {
        lock (_lock)
        {
            _active++;
            _lastActivity = _time.GetUtcNow();
        }
        Tick();
        return new Releaser(this);
    }

    void Release()
    {
        lock (_lock)
        {
            _active--;
            _lastActivity = _time.GetUtcNow();
        }
    }

    void Tick()
    {
        if (IsPreventingSleep && OperatingSystem.IsWindows())
            SetThreadExecutionState(ES_SYSTEM_REQUIRED); // 절전까지 남은 시간을 처음부터 다시 센다.
    }

    public void Dispose() => _timer.Dispose();

    sealed class Releaser(SleepGuard owner) : IDisposable
    {
        int _done;
        public void Dispose()
        {
            if (Interlocked.Exchange(ref _done, 1) == 0)
                owner.Release();
        }
    }

    const uint ES_SYSTEM_REQUIRED = 0x00000001;

    [DllImport("kernel32.dll")]
    static extern uint SetThreadExecutionState(uint esFlags);
}
