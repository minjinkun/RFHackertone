package com.nyangi.proctor.collector;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Local first stage. No Android dependencies, addresses, packet logging or network I/O. */
public final class BleAdmission {
    public enum Result { DROP_INVALID, DROP_ATTENDANCE, NEEDS_LOCATION }
    public enum Mode { INACTIVE, FIXED, PHONE, CODE }
    private static final Pattern KEY = Pattern.compile(
        "ibeacon:[0-9a-f]{32}:(0|[1-9][0-9]{0,4}):(0|[1-9][0-9]{0,4})|uid:[0-9a-f]{20}:[0-9a-f]{12}");
    private final Set<String> enrolled;
    private final long startMs, endMs;
    private final String scope;

    // Scope is a local token bound to the session, room and saved layout version.
    public BleAdmission(String scope, long startMs, long endMs, boolean verified,
                        Mode mode, Set<String> fixed, Set<String> temporary) {
        this.startMs = startMs;
        this.endMs = endMs;
        this.scope = scope;
        if (!verified || scope == null || scope.isEmpty() || mode == null || !complete(fixed)
                || (mode == Mode.PHONE && !complete(temporary))) {
            enrolled = Collections.emptySet();
        } else {
            enrolled = new HashSet<>(fixed);
            if (mode == Mode.PHONE) enrolled.addAll(temporary);
        }
    }

    private static boolean complete(Set<String> keys) {
        if (keys == null || keys.isEmpty()) return false;
        for (String key : keys) {
            if (key == null) return false;
            Matcher m = KEY.matcher(key);
            if (!m.matches()) return false;
            if (m.group(1) != null &&
                (Integer.parseInt(m.group(1)) > 65535 || Integer.parseInt(m.group(2)) > 65535)) {
                return false;
            }
        }
        return true;
    }

    private static String hex(byte[] data, int start, int end) {
        StringBuilder value = new StringBuilder();
        for (int i = start; i < end; i++) {
            value.append(Character.forDigit((data[i] & 255) >>> 4, 16));
            value.append(Character.forDigit(data[i] & 15, 16));
        }
        return value.toString();
    }

    private static int number(byte[] data, int index) {
        return (data[index] & 255) * 256 + (data[index+1] & 255);
    }

    // Supply ScanRecord manufacturer data for 0x004c and service data for FEAA, without headers.
    static String key(byte[] apple, byte[] eddy) {
        if ((apple == null) == (eddy == null)) return null;
        if (apple != null) {
            if (apple.length != 23 || apple[0] != 2 || apple[1] != 21) return null;
            return "ibeacon:" + hex(apple, 2, 18) + ":" + number(apple, 18) + ":" + number(apple, 20);
        }
        if ((eddy.length != 18 && eddy.length != 20) || eddy[0] != 0) return null;
        if (eddy.length == 20 && (eddy[18] != 0 || eddy[19] != 0)) return null;
        return "uid:" + hex(eddy, 2, 12) + ":" + hex(eddy, 12, 18);
    }

    public Result check(String currentScope, long timeMs, byte[] apple, byte[] eddy) {
        if (enrolled.isEmpty() || !scope.equals(currentScope) || timeMs < startMs || timeMs >= endMs)
            return Result.DROP_INVALID;
        String id = key(apple, eddy);
        if (id == null) return Result.DROP_INVALID;
        return enrolled.contains(id) ? Result.DROP_ATTENDANCE : Result.NEEDS_LOCATION;
    }
}
