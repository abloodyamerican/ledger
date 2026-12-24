package com.max.ledger;

/**
 * Plain-language messages for when the budget snapshot can't be saved. Plain Java with no
 * Android calls, so the wording can be checked without a phone. MainActivity works out the
 * facts (which app holds the files and what state it's in) and passes them here.
 */
final class SnapMessages {
    private SnapMessages() {}

    /** Google Drive's file provider authority starts with this; its app is com.google.android.apps.docs. */
    static final String DRIVE_AUTHORITY = "com.google.android.apps.docs";
    static final String DRIVE_PACKAGE = "com.google.android.apps.docs";

    /** What state the app behind the snapshot files is in. */
    enum Holder {
        /** The app answers and the files are there; something else went wrong. */
        OK,
        /** The app is installed but turned off (disabled in Settings > Apps). */
        OFF,
        /** The app isn't installed, or Android offloaded it to save space. */
        MISSING,
        /** The app is installed and on, but its file access isn't answering right now. */
        NOT_ANSWERING,
        /** The app answers, but the snapshot files themselves are gone (moved or deleted). */
        FILES_GONE
    }

    static boolean isDrive(String authority) {
        return authority != null && authority.startsWith(DRIVE_AUTHORITY);
    }

    /** The message the snapshot panel and the app's banner show. Never includes a file address. */
    static String saveFailed(String authority, Holder holder) {
        boolean drive = isDrive(authority);
        String app = drive ? "Google Drive" : "The app that holds the snapshot files";
        String keep = drive ? " Your Drive files stay set up, so nothing needs picking again." : "";
        switch (holder) {
            case OFF:
                return app + " is turned off on this phone, so the snapshot couldn't be saved. "
                        + (drive ? "Turn it back on in Settings > Apps > Drive" : "Turn it back on in Settings > Apps")
                        + ", then come back to Ledger." + keep;
            case MISSING:
                return app + (drive ? " isn't installed on this phone (or Android offloaded it)" : " isn't on this phone anymore")
                        + ", so the snapshot couldn't be saved. "
                        + (drive ? "Open or reinstall the Drive app, then come back to Ledger." + keep
                                 : "Reinstall it, or tap Change where to pick a new place.");
            case NOT_ANSWERING:
                return app + " isn't answering right now, so the snapshot couldn't be saved. "
                        + (drive ? "Open the Drive app once, then come back to Ledger." + keep
                                 : "Open that app once, then come back to Ledger.");
            case FILES_GONE:
                return "The snapshot files were moved or deleted"
                        + (drive ? " in Drive" : "") + ", so the snapshot couldn't be saved. Tap Change where to pick them again.";
            default:
                return "The snapshot couldn't be saved just now. Tap Update now to try again, or Change where to pick the files again.";
        }
    }

    /** Ledger lost its permission to the files (e.g. after a phone reset or the files were re-shared). */
    static String accessLost() {
        return "Ledger lost access to the snapshot files. Tap Change where to pick them again.";
    }
}
