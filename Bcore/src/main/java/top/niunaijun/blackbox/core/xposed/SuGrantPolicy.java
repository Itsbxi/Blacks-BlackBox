package top.niunaijun.blackbox.core.xposed;

public enum SuGrantPolicy {
    DENY(0),
    ONCE(1),
    MINUTES(2),
    ALWAYS(3);

    private final int value;

    SuGrantPolicy(int value) {
        this.value = value;
    }

    public int getValue() {
        return value;
    }

    public static SuGrantPolicy fromValue(int value) {
        for (SuGrantPolicy policy : values()) {
            if (policy.value == value) return policy;
        }
        throw new IllegalArgumentException("Unknown su grant policy: " + value);
    }

    public boolean isAllowed(long expiresAtMillis, long nowMillis) {
        switch (this) {
            case ONCE:
            case ALWAYS:
                return true;
            case MINUTES:
                return expiresAtMillis > nowMillis;
            case DENY:
            default:
                return false;
        }
    }

    public static long expiryForMinutes(long nowMillis, int minutes) {
        if (minutes <= 0) throw new IllegalArgumentException("Duration must be positive");
        long durationMillis = Math.multiplyExact((long) minutes, 60_000L);
        return Math.addExact(nowMillis, durationMillis);
    }
}
