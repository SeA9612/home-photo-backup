using System.Text.RegularExpressions;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Documents;
using System.Windows.Media;

namespace PhotoBackup.Pc;

/// <summary>
/// GitHub 릴리스 노트(마크다운)를 읽기 좋게 보여 준다. 릴리스 노트에 쓰는 형식만 다룬다:
/// 제목(#), 목록(- , 1. , 들여쓰기), 인용(>), 표(| |), 코드 블록(```), 굵게(**), 코드(`), 링크([글](주소) → 글).
/// 휴대폰 앱(ReleaseNotes.kt)과 같은 규칙이다.
/// </summary>
public static partial class ReleaseNotesView
{
    public enum Kind { Heading, Bullet, Quote, Paragraph, Code }

    public sealed record Block(Kind Kind, string Text, int Depth = 0, string? Marker = null, bool Bold = false);

    [GeneratedRegex(@"^(\s*)(?:[-*+]|(\d+[.)]))\s+(.*)$")]
    private static partial Regex BulletLine();
    [GeneratedRegex(@"^#{1,6}\s+(.*)$")]
    private static partial Regex HeadingLine();
    [GeneratedRegex(@"^\s*([-*_])(\s*\1){2,}\s*$")]
    private static partial Regex RuleLine();
    [GeneratedRegex(@"^\|?[\s:|-]+\|?$")]
    private static partial Regex TableSeparator();
    [GeneratedRegex(@"\[([^\]]+)\]\([^)]*\)")]
    private static partial Regex Link();

    public static List<Block> Parse(string markdown)
    {
        var blocks = new List<Block>();
        System.Text.StringBuilder? fence = null;
        var afterBlank = true; // 빈 줄 다음 줄은 앞 블록에 이어 붙이지 않는다.
        var inTable = false;   // 바로 앞 줄이 표의 행이었는지
        foreach (var raw0 in markdown.Replace("\r\n", "\n").Split('\n'))
        {
            var raw = raw0.Replace("\t", "    ").TrimEnd();
            if (raw.TrimStart().StartsWith("```"))
            {
                if (fence is null) fence = new();
                else { blocks.Add(new Block(Kind.Code, fence.ToString().TrimEnd('\n'))); fence = null; }
                afterBlank = true;
                continue;
            }
            if (fence is not null) { fence.Append(raw).Append('\n'); continue; }
            if (raw.Length == 0 || string.IsNullOrWhiteSpace(raw)) { afterBlank = true; inTable = false; continue; }

            var line = raw.Trim();
            var prev = blocks.Count > 0 ? blocks[^1] : null;
            var continues = !afterBlank;
            afterBlank = false;
            var heading = HeadingLine().Match(line);
            var bullet = BulletLine().Match(raw);

            if (heading.Success)
            {
                // 릴리스 제목("사진 백업 0.1.5")은 위에 이미 버전이 보이므로 뺀다.
                if (!heading.Groups[1].Value.StartsWith("사진 백업"))
                    blocks.Add(new Block(Kind.Heading, heading.Groups[1].Value));
            }
            else if (RuleLine().IsMatch(line))
                afterBlank = true;
            else if (line.StartsWith('|'))
            {
                // 표는 행마다 칸을 ' · '로 이어 한 줄로 보이고, 첫 행(머리글)은 굵게 한다. 구분선(|---|)은 뺀다.
                if (!TableSeparator().IsMatch(line))
                {
                    var cells = line.Trim('|').Split('|').Select(c => c.Trim()).Where(c => c.Length > 0);
                    blocks.Add(new Block(Kind.Paragraph, string.Join(" · ", cells), Bold: !inTable));
                }
            }
            else if (bullet.Success)
                blocks.Add(new Block(Kind.Bullet, bullet.Groups[3].Value, Math.Min(bullet.Groups[1].Value.Length / 2, 3),
                    bullet.Groups[2].Success ? bullet.Groups[2].Value : null));
            else if (line.StartsWith('>'))
            {
                var text = line[1..].Trim();
                if (text.Length == 0) { }
                else if (continues && prev is { Kind: Kind.Quote }) blocks[^1] = prev with { Text = prev.Text + " " + text };
                else blocks.Add(new Block(Kind.Quote, text));
            }
            // 줄바꿈만 하고 이어 쓴 줄은 앞 문단·목록에 붙인다.
            else if (continues && prev is { Kind: Kind.Paragraph } && !inTable)
                blocks[^1] = prev with { Text = prev.Text + " " + line };
            else if (continues && prev is { Kind: Kind.Bullet } && raw.StartsWith(' '))
                blocks[^1] = prev with { Text = prev.Text + " " + line };
            else
                blocks.Add(new Block(Kind.Paragraph, line));
            inTable = line.StartsWith('|');
        }
        if (fence is not null)
            blocks.Add(new Block(Kind.Code, fence.ToString().TrimEnd('\n')));
        return blocks;
    }

    /// <summary>**굵게**는 굵은 글씨로, `코드`는 그대로(안의 ** 는 굵게로 보지 않음), [링크](주소)는 글자만 남긴다.</summary>
    public static IEnumerable<Inline> Inlines(string text)
    {
        var segments = text.Split('`');
        for (var s = 0; s < segments.Length; s++)
        {
            if (s % 2 == 1 && s < segments.Length - 1)
            {
                yield return new Run(segments[s]) { FontFamily = new FontFamily("Consolas") };
                continue;
            }
            if (s % 2 == 1)
                yield return new Run("`");
            var parts = Link().Replace(segments[s], m => m.Groups[1].Value).Split("**");
            for (var i = 0; i < parts.Length; i++)
            {
                if (i % 2 == 1 && i < parts.Length - 1)
                    yield return new Bold(new Run(parts[i]));
                else
                    yield return new Run((i % 2 == 1 ? "**" : "") + parts[i]); // 짝이 맞지 않는 ** 는 글자로 둔다
            }
        }
    }

    /// <summary>panel을 비우고 릴리스 노트로 채운다. 너무 길면 앞부분만 보인다.</summary>
    public static void Fill(Panel panel, string markdown, int maxBlocks = 40, int maxChars = 2000)
    {
        panel.Children.Clear();
        var text = (Brush)panel.FindResource("TextBrush");
        var muted = (Brush)panel.FindResource("MutedBrush");
        var accent = (Brush)panel.FindResource("AccentBrush");
        var soft = (Brush)panel.FindResource("AccentSoftBrush");
        var all = Parse(markdown);
        // 블록 수와 글자 수 둘 다 넘지 않는 만큼만 보인다.
        var total = 0;
        var blocks = all.Take(maxBlocks).TakeWhile(b => (total += b.Text.Length) <= maxChars).ToList();
        if (blocks.Count == 0 && all.Count > 0)
            blocks.Add(all[0]);

        TextBlock Make(string s, Brush fg)
        {
            var tb = new TextBlock { TextWrapping = TextWrapping.Wrap, Foreground = fg };
            tb.Inlines.AddRange(Inlines(s));
            return tb;
        }

        foreach (var (block, i) in blocks.Select((b, i) => (b, i)))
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
                    var dot = new TextBlock { Text = block.Marker ?? (block.Depth == 0 ? "•" : "◦"), Foreground = accent, Width = block.Marker is null ? 14 : 22 };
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
                case Kind.Code:
                    panel.Children.Add(new Border
                    {
                        Background = (Brush)panel.FindResource("PageBrush"),
                        CornerRadius = new CornerRadius(6),
                        Padding = new Thickness(8, 6, 8, 6),
                        Margin = new Thickness(0, 2, 0, 4),
                        Child = new TextBlock { Text = block.Text, FontFamily = new FontFamily("Consolas"), Foreground = text, TextWrapping = TextWrapping.Wrap },
                    });
                    break;
                default:
                    var para = Make(block.Text, muted);
                    if (block.Bold)
                        para.FontWeight = FontWeights.Bold;
                    para.Margin = new Thickness(0, 1, 0, 1);
                    panel.Children.Add(para);
                    break;
            }
        }
        if (blocks.Count < all.Count)
            panel.Children.Add(new TextBlock { Text = "… 나머지 내용은 GitHub 릴리스 페이지에서 볼 수 있습니다.", Foreground = muted, Margin = new Thickness(0, 4, 0, 0) });
        panel.Visibility = panel.Children.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
    }
}
