package uk.local.treadmill;

/** Second safety check: speeds only from 0.50 to 11.00, incline only 0 to 15. The page controls when start is sent. */
final class ReadOnly {
    private static final int[] QUERIES = { 0x0C,0xBB,0x24,0x25,0x26,0x27,0x02,0x03,0x04,0x06,0x1F,0xA0,0xB0,0xB2,
            0xB3,0xB4,0xB5,0xB6,0xB7,0xB8,0xB9,0xBA,0x0B,0x18,0x19,0x1A,0x1B };

    /** Takes the message as hex digits; returns its bytes, or null if not allowed. */
    static byte[] parse(String hex) {
        if (hex == null || !hex.matches("[0-9A-Fa-f]{8}([0-9A-Fa-f]{2})?")) return null;
        byte[] f = new byte[hex.length() / 2];
        for (int i = 0; i < f.length; i++) f[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        // Keep-alive, start, stop/reset, normal mode, enable the console Start key
        if (hex.toUpperCase().matches("55170101|550A0100|550A0101|550A0102|55150100|55080101")) return f;
        if (f.length == 5) {
            int whole = f[3] & 0xFF, hundredths = f[4] & 0xFF, speed = whole * 100 + hundredths;
            boolean ok = f[0] == 0x55 && f[1] == 0x0F && f[2] == 2 && hundredths < 100 && speed >= 50 && speed <= 1100;
            return ok ? f : null;
        }
        // Incline level 0 to 15
        if (f.length == 4 && f[0] == 0x55 && f[1] == 0x11 && f[2] == 1 && (f[3] & 0xFF) <= 15) return f;
        if (f.length != 4 || f[0] != 0x55 || f[2] != 1 || (f[3] & 0xFF) != 0xFF) return null;
        for (int q : QUERIES) if (q == (f[1] & 0xFF)) return f;
        return null;
    }
}
