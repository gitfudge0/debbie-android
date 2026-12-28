# Design System: Debbie

The values live in `Theme.kt` (`DebbieColors`, `CardShape`, `PillShape`, `AppFont`). This file explains how to use them.

## Colors

Dark is the default, because posters and video look best on it. Light is a full alternative.

| Role | Dark | Light | Use |
|---|---|---|---|
| Paper | `#0D0B1A` | `#F6F5FB` | Screen background |
| Bone | `#1A1730` | `#FFFFFF` | Cards, rows, tab bar, poster placeholders |
| Ink | `#F3F1FA` | `#1A1730` | Text and icons |
| Faint | `#322D4D` | `#DAD6E8` | 1dp borders |
| Signal (`primary`) | `#A08AFF` | `#6A45E0` | Primary buttons, selection, focus, progress |
| Danger | `#FF7D90` | `#C2304A` | Destructive actions and errors only |
| Sap | `#7FD6A0` | `#2E6B45` | Ready |
| Amber | `#EBC063` | `#8F5E00` | In progress |

Secondary text is Ink at 72%, captions at 60%, disabled content at 40%. Status hues always come with a text label.

## Type

The system sans-serif, in regular and bold. Headline 30sp for screen titles, title 17sp for section headers, body 14sp, captions 12 to 13sp. Sentence case everywhere, including buttons and pills.

## Shape and spacing

- 12dp corners (`CardShape`) on cards, rows, buttons, fields, and posters. Full rounding (`PillShape`) for pills, toggles, and progress bars.
- No shadows. Surfaces stand out by tone.
- Spacing follows a 4dp grid. Screen margins are 20dp at the sides and 24dp at the top and bottom, on top of the system bars.

## Components

- **Poster tile:** 116dp wide, 2:3, title and one line of detail below. Without a poster the title fills the tile. In "Continue watching" it has a play badge and a progress bar.
- **Poster row:** a title and a horizontal row that scrolls to the screen edge.
- **Title page:** backdrop fading into the background, title, year and rating, one Play or Resume button, description, then episodes by season.
- **Primary button (`DebbieButton`):** Signal fill. One per card where possible.
- **Secondary button (`DebbieOutlinedButton`):** outlined. The destructive variant uses Danger.
- **Tab bar:** Home, Search, Torrents, Account. Hidden on detail pages.
- **Toggle and checkbox:** `DebbieToggle` and `DebbieCheckbox`, not the Material ones.
