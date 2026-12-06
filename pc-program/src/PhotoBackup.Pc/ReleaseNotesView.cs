using System.Text.RegularExpressions;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Documents;
using System.Windows.Media;

namespace PhotoBackup.Pc;

/// <summary>
/// GitHub 릴리스 노트(마크다운)를 읽기 좋게 보여 준다. 릴리스 노트에 쓰는 형식만 다룬다:
/// 제목(#), 목록(- , 들여쓰기), 인용(>), 굵게(**), 코드(`), 링크([글](주소) → 글).
/// </summary>
public static partial class ReleaseNotesView
{
    public enum Kind { Heading, Bullet, Quote, Paragraph }

    public sealed record Block(Kind Kind, string Text, int Depth = 0);

    [GeneratedRegex(@"^(\s*)[-*]\s+(.*)$")]
    private static partial Regex BulletLine();
    [GeneratedRegex(@"^#{1,6}\s+(.*)$")]
    private static partial Regex HeadingLine();
    [GeneratedRegex(@"\[([^\]]+)\]\([^)]*\)")]
    private static partial Regex Link();

    public static List<Block> Parse(string markdown)
    {
        var blocks = new List<Block>();
        var inFence = false;
        foreach (var raw in markdown.Replace("\r\n", "\n").Split('\n'))
        {
            var line = raw.TrimEnd();
            if (line.TrimStart().StartsWith("```")) { inFence = !inFence; continue; }
            if (inFence) { if (line.Length > 0) blocks.Add(new Block(Kind.Paragraph, line.Trim())); continue; }
            if (line.Length == 0) continue;

            var heading = HeadingLine().Match(line);
            var bullet = BulletLine().Match(line);
            if (heading.Success)
            {
                // 릴리스 제목("사진 백업 0.1.5")은 위에 이미 버전이 보이므로 뺀다.
                if (!heading.Groups[1].Value.StartsWith("사진 백업"))
                    blocks.Add(new Block(Kind.Heading, heading.Groups[1].Value));
            }
            else if (bullet.Success)
                blocks.Add(new Block(Kind.Bullet, bullet.Groups[2].Value, Math.Min(bullet.Groups[1].Value.Length / 2, 3)));
            else if (line.StartsWith('>'))
                blocks.Add(new Block(Kind.Quote, line[1..].Trim()));
            else if (blocks.Count > 0 && blocks[^1] is { Kind: Kind.Paragraph } p && !raw.StartsWith(' '))
                blocks[^1] = p with { Text = p.Text + " " + line.Trim() }; // 줄바꿈만 하고 이어 쓴 문단
            else if (blocks.Count > 0 && blocks[^1] is { Kind: Kind.Bullet } b && raw.StartsWith(' '))
                blocks[^1] = b with { Text = b.Text + " " + line.Trim() };
            else
                blocks.Add(new Block(Kind.Paragraph, line.Trim()));
        }
        return blocks;
    }

    /// <summary>**굵게**는 굵은 글씨로, `코드`와 [링크](주소)는 글자만 남긴다.</summary>
    public static IEnumerable<Inline> Inlines(string text)
    {
        var plain = Link().Replace(text, m => m.Groups[1].Value).Replace("`", "");
        var parts = plain.Split("**");
        for (var i = 0; i < parts.Length; i++)
        {
            if (i % 2 == 1 && i < parts.Length - 1)
                yield return new Bold(new Run(parts[i]));
            else
                yield return new Run((i % 2 == 1 ? "**" : "") + parts[i]); // 짝이 맞지 않는 ** 는 글자로 둔다
        }
    }

    /// <summary>panel을 비우고 릴리스 노트로 채운다. 너무 길면 앞부분만 보인다.</summary>
    public static void Fill(Panel panel, string markdown, int maxBlocks = 30)
    {
        panel.Children.Clear();
        var text = (Brush)panel.FindResource("TextBrush");
        var muted = (Brush)panel.FindResource("MutedBrush");
        var accent = (Brush)panel.FindResource("AccentBrush");
        var soft = (Brush)panel.FindResource("AccentSoftBrush");
        var blocks = Parse(markdown);

        TextBlock Make(string s, Brush fg)
        {
            var tb = new TextBlock { TextWrapping = TextWrapping.Wrap, Foreground = fg };
            tb.Inlines.AddRange(Inlines(s));
            return tb;
        }

        foreach (var (block, i) in blocks.Take(maxBlocks).Select((b, i) => (b, i)))
        {
            switch (block.Kind)
            {
                case Kind.Heading:
                    var h = Make(block.Text, text);
                    h.FontWeight = FontWeights.Bold;
                    h.Margin = new Thickness(0, i == 0 ? 0 : 10, 0, 2);
                    panel.Children.Add(h);
                    break;
                case Kind.Bullet:
                    var row = new DockPanel { Margin = new Thickness(block.Depth * 16, 1, 0, 1) };
                    var dot = new TextBlock { Text = block.Depth == 0 ? "•" : "◦", Foreground = accent, Width = 14 };
                    DockPanel.SetDock(dot, Dock.Left);
                    row.Children.Add(dot);
                    row.Children.Add(Make(block.Text, muted));
                    panel.Children.Add(row);
                    break;
                case Kind.Quote:
                    panel.Children.Add(new Border
                    {
                        Background = soft,
                        BorderBrush = accent,
                        BorderThickness = new Thickness(3, 0, 0, 0),
                        CornerRadius = new CornerRadius(6),
                        Padding = new Thickness(10, 6, 10, 6),
                        Margin = new Thickness(0, 2, 0, 4),
                        Child = Make(block.Text, text),
                    });
                    break;
                default:
                    var para = Make(block.Text, muted);
                    para.Margin = new Thickness(0, 1, 0, 1);
                    panel.Children.Add(para);
                    break;
            }
        }
        if (blocks.Count > maxBlocks)
            panel.Children.Add(new TextBlock { Text = "… 나머지 내용은 GitHub 릴리스 페이지에서 볼 수 있습니다.", Foreground = muted, Margin = new Thickness(0, 4, 0, 0) });
        panel.Visibility = panel.Children.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
    }
}
