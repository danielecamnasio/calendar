# Calendar icon artwork

Original SVG designs:
- Calendario.svg: fixed install/app icon, with the original MER 30 glyphs.
- Calendario_senza_data.svg: source background for dynamic calendar artwork.
- Nextcloud.svg: original icon used in the account row inside the app.

Calendar launch icons are native adaptive icons with a full-bleed colored
background and transparent foreground. The inner 72 dp of the 108 dp adaptive
canvas maps to the original SVG. The system supplies its own mask; no white
outer frame, inset white background or extra squircle is included in the icon.

The seven Italian weekday labels and 31 numbers are Nunito Sans outlines
(SIL OFL 1.1) from the font in the email-win project. Numbers are 270 units
tall (previously 236) and weekdays 93 units, centered in their original areas.
Layer-list foregrounds combine them in all 217 possible date/weekday pairs.

The fixed install/app icon retains the source squircle and transparent corners.
Android does not support SVG filters directly; the extremely subtle blurred
edge highlight is approximated by two translucent strokes. No launcher font
or PNG is required. The in-app Nextcloud SVG's ring mask is represented by
native vector contours.

The app starts with a fixed adaptive launcher fallback on fresh installs, then
enables today's activity alias and disables the old one. Date/clock/timezone
changes, boot, package updates, foreground resumes and a midnight alarm
refresh the selection. Launchers control their own icon mask, decoration and
refresh timing.
