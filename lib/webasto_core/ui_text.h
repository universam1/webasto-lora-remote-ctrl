#pragma once
// OLED language: German by default, English with -D UI_LANG_EN. UI_TXT(de, en) picks the literal at
// compile time, so only one text ends up in flash. UI_DEC is the decimal separator.
// Umlauts are written as ae/oe/ue (the OLED font has no reliable umlauts).
#ifdef UI_LANG_EN
#define UI_TXT(de, en) en
#define UI_DEC_FMT "."
#define UI_DEC_CHAR '.'
#else
#define UI_TXT(de, en) de
#define UI_DEC_FMT ","
#define UI_DEC_CHAR ','
#endif
