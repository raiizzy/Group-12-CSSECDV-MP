package Controller;

import Controller.Authentication.SignedInUser;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

public final class Authorization {

    public enum Permission {
        VIEW_PRODUCTS, PURCHASE_PRODUCT, MANAGE_PRODUCTS,
        VIEW_OWN_HISTORY, VIEW_ALL_HISTORY,
        MANAGE_USERS, VIEW_LOGS
    }

    private static final Map<Permission, Set<Integer>> RULES = new EnumMap<>(Permission.class);
    static {
        RULES.put(Permission.VIEW_PRODUCTS,    roles(Authentication.CLIENT, Authentication.STAFF, Authentication.MANAGER));
        RULES.put(Permission.PURCHASE_PRODUCT, roles(Authentication.CLIENT));
        RULES.put(Permission.MANAGE_PRODUCTS,  roles(Authentication.STAFF, Authentication.MANAGER));
        RULES.put(Permission.VIEW_OWN_HISTORY, roles(Authentication.CLIENT));
        RULES.put(Permission.VIEW_ALL_HISTORY, roles(Authentication.MANAGER));
        RULES.put(Permission.MANAGE_USERS,     roles(Authentication.ADMIN));
        RULES.put(Permission.VIEW_LOGS,        roles(Authentication.ADMIN));
    }

    private static Authentication authentication;
    private static Supplier<SignedInUser> session;
    private static SQLite sqlite;
    private static Runnable onSessionInvalid;

    private Authorization() { }

    private static Set<Integer> roles(Integer... r) {
        return Collections.unmodifiableSet(new HashSet<>(Arrays.asList(r)));
    }

    public static synchronized void configure(Authentication auth, Supplier<SignedInUser> currentUser,
                                              SQLite db, Runnable sessionInvalidHandler) {
        authentication = auth;
        session = currentUser;
        sqlite = db;
        onSessionInvalid = sessionInvalidHandler;
    }

    /** Enforcing check: true only if the user's CURRENT database role grants the permission. Logs denials. */
    public static boolean can(Permission permission) {
        return check(permission, true);
    }

    /** Quiet check for UI visibility decisions. Does not log an ordinary denial. Still fails securely. */
    public static boolean has(Permission permission) {
        return check(permission, false);
    }

    /** Throws SecurityException unless allowed. Use in data-layer code so a forged UI call cannot succeed. */
    public static void require(Permission permission) {
        if (!can(permission)) {
            throw new SecurityException("Access denied");
        }
    }

    /** Username of the current session, or null if signed out. Data-layer code uses this, never a UI value. */
    public static String currentUsername() {
        try {
            SignedInUser user = session == null ? null : session.get();
            return user == null ? null : user.getUsername();
        } catch (Exception failure) {
            return null;
        }
    }

    private static boolean check(Permission permission, boolean logDenial) {
        SignedInUser user = null;
        try {
            user = session == null ? null : session.get();
            if (permission == null || authentication == null || user == null) {
                if (logDenial) {
                    logViolation(user == null ? null : user.getUsername(), "no valid session");
                }
                return false;
            }
            int currentRole = authentication.currentRole(user);   // re-read from DB every time
            if (currentRole != user.getRole()) {                  // role changed / disabled mid-session
                logViolation(user.getUsername(), "stale session role");
                invalidate();
                return false;
            }
            Set<Integer> allowed = RULES.get(permission);
            if (allowed != null && allowed.contains(currentRole)) {
                return true;
            }
            if (logDenial) {
                logViolation(user.getUsername(), permission.name());
            }
            return false;
        } catch (Exception failure) {                             // fail securely: deny + unprivileged state
            invalidate();
            return false;
        }
    }

    public static void logViolation(String username, String resource) {
        try {
            if (sqlite != null) {
                sqlite.addLogs("ACCESS_DENIED", username == null ? "unknown" : username,
                        "Attempted access to " + resource, Instant.now().toString());
            }
        } catch (Exception ignored) {
            // logging must never break the app or leak details
        }
    }

    private static void invalidate() {
        try {
            if (onSessionInvalid != null) {
                onSessionInvalid.run();
            }
        } catch (Exception ignored) { }
    }
}