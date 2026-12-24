package quay.ui.shared.tv

/**
 * How wide the TV app lays its pages out in dp, whatever the screen's pixels: 1280 x 720 dp, so that a 1080p TV draws
 * everything one and a half times as large as a desktop browser would. Every page then has its desktop layout, which
 * needs 840 dp beside the rail, its gutters and the safe area (188 dp). And the smallest text there, of 12 sp, is 18
 * pixels large, which still reads from a sofa. Android TV's own 960 dp leave a page too little, and a phone's layout.
 */
const val TV_WIDTH_DP = 1280f

/**
 * How wide a TV's screen is in dp for a film's subtitles, whatever [TV_WIDTH_DP] makes of the pages: Android TV's
 * width, where 18 sp are 36 pixels at 1080p.
 */
const val TV_SUBTITLE_WIDTH_DP = 960f
