"""Draw the retry study as an SVG. Usage: python3 lab/bias_chart.py study.csv > chart.svg"""

import csv
import sys

TRUTH = 4.0
LEFT, RIGHT, LOW, HIGH = 330, 720, 3.3, 4.6
COLORS = {"every commit": "#f47230", "ledger": "#257de0"}
INK, MUTED, RULE = "#191919", "#666666", "#dddddd"


def x(value):
    """Map a waiting time to a horizontal position."""
    return LEFT + (value - LOW) / (HIGH - LOW) * (RIGHT - LEFT)


def text(px, py, content, color=INK, anchor="start", weight=400, size=13):
    """One SVG label."""
    return (
        f'<text x="{px:.1f}" y="{py:.1f}" fill="{color}" text-anchor="{anchor}" '
        f'font-weight="{weight}" font-size="{size}">{content}</text>'
    )


def render(rows):
    """Mean estimate, average interval and coverage for each scenario and counting rule."""
    names = list(dict.fromkeys(r["scenario"] for r in rows))
    bottom = 104 + 62 * len(names)
    first = rows[0]
    out = [
        f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 860 {bottom + 62}" '
        'font-family="system-ui, sans-serif" role="img">',
        "<title>Estimated mean wait under five failure patterns, by counting rule</title>",
        f'<rect width="860" height="{bottom + 62}" fill="#ffffff"/>',
        text(
            20,
            30,
            "What retries do to an estimate whose true value is 4",
            weight=600,
            size=17,
        ),
    ]
    for i, (name, color) in enumerate(COLORS.items()):
        px = 20 + 200 * i
        out.append(f'<circle cx="{px + 6}" cy="53" r="5" fill="{color}"/>')
        label = (
            "count every commit"
            if name == "every commit"
            else "SeedLedger, one per seed"
        )
        out.append(text(px + 18, 57, label, MUTED))
    out.append(text(840, 84, "95% interval contains 4", MUTED, "end", size=12))
    for tick in (3.5, 4.0, 4.5):
        out.append(
            f'<line x1="{x(tick):.1f}" x2="{x(tick):.1f}" y1="92" y2="{bottom}" '
            f'stroke="{INK if tick == TRUTH else RULE}" stroke-width="1"/>'
        )
        out.append(text(x(tick), bottom + 18, f"{tick:g}", MUTED, "middle", size=12))
    for i, name in enumerate(names):
        top = 104 + 62 * i
        head, _, rest = name.partition("; ")
        out.append(text(20, top + (18 if rest else 26), head))
        if rest:
            out.append(text(20, top + 36, rest, MUTED, size=12))
        for row in (r for r in rows if r["scenario"] == name):
            color = COLORS[row["counting"]]
            y = top + (12 if row["counting"] == "every commit" else 32)
            if not row["mean_estimate"]:
                refused = f"refused in {row['refused']} of {row['experiments']}"
                out.append(text(x(TRUTH) + 10, y + 4, refused, INK, size=12))
                out.append(text(840, y + 4, "none", INK, "end"))
                continue
            mean, half = float(row["mean_estimate"]), float(row["mean_half_width"])
            out.append(
                f'<line x1="{x(mean - half):.1f}" x2="{x(mean + half):.1f}" y1="{y}" y2="{y}" '
                f'stroke="{color}" stroke-width="2" stroke-linecap="round"/>'
            )
            out.append(f'<circle cx="{x(mean):.1f}" cy="{y}" r="5" fill="{color}"/>')
            share = f"{100 * float(row['coverage_95']):.0f}%"
            out.append(text(840, y + 4, share, INK, "end", 600))
    note = (
        f"M/M/1 mean wait at 80% load. Dot: mean of {first['experiments']} experiments with "
        f"{first['seeds']} seeds each. Bar: average 95% interval."
    )
    out += [text(20, bottom + 44, note, MUTED, size=12), "</svg>"]
    return "\n".join(out) + "\n"


if __name__ == "__main__":
    with open(sys.argv[1], encoding="utf-8") as data:
        sys.stdout.write(render(list(csv.DictReader(data))))
