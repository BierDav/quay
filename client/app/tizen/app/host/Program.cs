using System;
using System.Linq;
using DotKtX.Compose.Tizen.Host;
using DotKtX.Compose.Tizen.Player;
using Tizen.Applications;
using Tizen.NUI;
using Tizen.NUI.BaseComponents;
using Tizen.System;

namespace Quay.Host;

/// <summary>Shows Quay's Kotlin UI, libtvscene.so. When that fails, it says why on the screen: a TV's log is hard to reach.</summary>
internal sealed partial class Program : NUIApplication
{
    private ComposeHost? _host;
    private IScenePlayer? _player;
    private NativeScene? _scene;
    private TextLabel? _message;

    protected override void OnCreate()
    {
        base.OnCreate();
        OnStarting();
        var window = Window.Default;
        try
        {
            var directories = Current.DirectoryInfo;
            Crashes.Watch(directories.Data);
            NativeLibraries.Install();
            IScenePlayer player = new AwakePlayer(new PlayerBridge(() =>
            {
                var backend = TizenMediaBackend.ForWindow(window);
                Observe(backend);
                return backend;
            }, Log.Warn), new ScreenSaver().HoldOff);
            Observe(ref player);
            _player = player;
            var textInput = new TextInput(() =>
            {
                var field = new TizenTextField(window);
                Observe(field);
                return field;
            });
            Observe(textInput);
            var services = new SceneServices(_player, Exit, textInput);
            var scene = _scene = new NativeScene(new Watched(services, Say), directories.Data.TrimEnd('/'), directories.Cache.TrimEnd('/'), Locale(), TizenDevice.Read());
            services.PlayerStateChanged += scene.SetPlayerState;
            services.TextInputStateChanged += scene.SetTextInputState;
            IComposeSceneHost drawn = scene;
            Observe(ref drawn);
            _host = new ComposeHost(window, drawn, key =>
            {
                Leave(key.Key, key.Action == RemoteKeyAction.Up);
                return true;
            }, textInput);
        }
        catch (Exception e)
        {
            Log.Error(e.ToString());
            Crashes.Keep(e);
            Say($"{e.GetType().Name}: {e.Message}");
            string? down = null;
            window.KeyEvent += (_, k) =>
            {
                var key = RemoteKeys.Convert(k.Key, ref down);
                Leave(key.Key, key.Action == RemoteKeyAction.Up);
            };
        }
    }

    // TestPort/ has the other halves. Without it, the compiler leaves out these methods and every call of them.
    partial void OnStarting();
    partial void OnProblem(string problem);
    partial void OnEnding();
    partial void OnShown(bool shown);
    partial void Observe(IMediaBackend backend);
    partial void Observe(ref IScenePlayer player);
    partial void Observe(TextInput input);
    partial void Observe(ITextField field);
    partial void Observe(ref IComposeSceneHost scene);

    private void Leave(RemoteKey key, bool released)
    {
        if (released && key is RemoteKey.Back or RemoteKey.Exit) Exit();
    }

    /// <summary>The TV's language, such as de-AT.</summary>
    private static string Locale()
    {
        try { return SystemSettings.LocaleLanguage.Split('.')[0].Replace('_', '-'); }
        catch (Exception e)
        {
            Log.Warn($"no language: {e.Message}");
            return "en";
        }
    }

    /// <summary>On the UI thread. The first problem stays: later ones follow from it.</summary>
    private void Say(string problem)
    {
        if (_message != null) return;
        OnProblem(problem);
        var size = Window.Default.WindowSize;
        _message = new TextLabel
        {
            Text = $"Something in Quay doesn't work on this TV.\n{problem}\nBack leaves the app.",
            MultiLine = true,
            Position2D = new Position2D(size.Width / 10, size.Height / 3),
            Size2D = new Size2D(size.Width * 8 / 10, size.Height / 3),
            PixelSize = size.Height / 30,
            TextColor = Color.White,
            BackgroundColor = Color.Black,
        };
        // Above the scene.
        Window.Default.GetDefaultLayer().Add(_message);
    }

    protected override void OnPause()
    {
        _scene?.AppEvent(AppEvent.Hidden);
        OnShown(false);
        base.OnPause();
    }

    protected override void OnResume()
    {
        base.OnResume();
        _scene?.AppEvent(AppEvent.Shown);
        OnShown(true);
    }

    protected override void OnLowMemory(LowMemoryEventArgs e)
    {
        if (e.LowMemoryStatus is LowMemoryStatus.SoftWarning or LowMemoryStatus.HardWarning) _scene?.AppEvent(AppEvent.LowMemory);
        base.OnLowMemory(e);
    }

    protected override void OnTerminate()
    {
        OnEnding();
        _host?.Dispose();
        _player?.Dispose();
        base.OnTerminate();
    }

    private static void Main(string[] args) => new Program().Run(args);

    /// <summary>Tells when a C function of the scene failed; it logs that as "tvs_init: …" (Exports.cs).</summary>
    private sealed class Watched : ISceneServices
    {
        private readonly ISceneServices _services;
        private readonly Action<string> _failed;

        public Watched(ISceneServices services, Action<string> failed) => (_services, _failed) = (services, failed);

        void ISceneServices.Log(int level, string message)
        {
            _services.Log(level, message);
            var line = message.Split('\n').First();
            if (level >= 3 && line.StartsWith("tvs_", StringComparison.Ordinal)) CoreApplication.Post(() => _failed(line));
        }

        public void Exit() => _services.Exit();
        public void OpenBrowser(string url) => _services.OpenBrowser(url);
        public void Player(PlayerCommand command) => _services.Player(command);
        public void SetVideoRect(VideoRect rect) => _services.SetVideoRect(rect);
        public void TextInput(TextInputRequest request) => _services.TextInput(request);
    }
}
