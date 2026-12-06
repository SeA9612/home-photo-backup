using System.Windows;
using System.Windows.Controls;

namespace PhotoBackup.Pc;

/// <summary>한 줄 입력을 받는 작은 창.</summary>
static class TextPrompt
{
    /// <returns>확인을 누르면 입력값, 취소하면 null.</returns>
    public static string? Ask(Window owner, string title, string message, string initial, int maxLength)
    {
        var box = new TextBox { Text = initial, MaxLength = maxLength, Margin = new Thickness(0, 10, 0, 0), Padding = new Thickness(6, 4, 6, 4) };
        var ok = new Button { Content = "확인", IsDefault = true, Margin = new Thickness(0, 0, 8, 0) };
        if (Application.Current.TryFindResource("PrimaryButton") is Style primary) ok.Style = primary;
        var cancel = new Button { Content = "취소", IsCancel = true };
        var buttons = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Right, Margin = new Thickness(0, 14, 0, 0) };
        buttons.Children.Add(ok);
        buttons.Children.Add(cancel);
        var panel = new StackPanel { Margin = new Thickness(18) };
        panel.Children.Add(new TextBlock { Text = message, TextWrapping = TextWrapping.Wrap });
        panel.Children.Add(box);
        panel.Children.Add(buttons);

        var window = new Window
        {
            Title = title,
            Owner = owner,
            Content = panel,
            Width = 420,
            SizeToContent = SizeToContent.Height,
            ResizeMode = ResizeMode.NoResize,
            WindowStartupLocation = WindowStartupLocation.CenterOwner,
            ShowInTaskbar = false,
            FontFamily = owner.FontFamily,
            FontSize = owner.FontSize,
            Foreground = owner.Foreground,
            Background = owner.Background,
        };
        ok.Click += (_, _) => window.DialogResult = true;
        window.Loaded += (_, _) =>
        {
            box.Focus();
            box.SelectAll();
        };
        return window.ShowDialog() == true ? box.Text : null;
    }
}
