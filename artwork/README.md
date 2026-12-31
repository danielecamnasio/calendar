# Calendar icon artwork

The two original SVGs are the source designs. The install/application icon
is the undated squircle, converted to a native Android vector drawable.
The 7 weekday abbreviations and 31 numbers are Nunito Sans outlines (SIL OFL 1.1),
converted from the font in the email-win project. Android layer-list resources
combine them in all 217 possible date/weekday pairs. Italian abbreviations:
LUN, MAR, MER, GIO, VEN, SAB, DOM.

The squircle has transparent corners; there is no white outer background.
Android does not support SVG filters directly, so the very subtle edge highlight
is approximated by two translucent strokes. No font files or raster assets
are required to render the icon.

The app starts with a static launcher fallback on fresh installs, then enables
today's activity alias and disables the old one. Date/clock/timezone changes,
boot, package updates, foreground resumes and a midnight alarm refresh the
selection. Some third-party launchers cache activity icons or home shortcuts;
the OS/launcher controls its own icon mask, decoration and refresh timing.
