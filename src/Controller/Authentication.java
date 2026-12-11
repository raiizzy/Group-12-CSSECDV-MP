package Controller;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

public final class Authentication {
    public static final String LOGIN_FAILURE = "Invalid username and/or password.";
    public static final int DISABLED = 1;
    public static final int CLIENT = 2;
    public static final int STAFF = 3;
    public static final int MANAGER = 4;
    public static final int ADMIN = 5;

    private static final int MAX_FAILURES = 5;
    private static final int MIN_PASSWORD_LENGTH = 12;
    private static final int MAX_PASSWORD_LENGTH = 64;
    private static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9]{1,32}");
    private static final String ACCOUNT_COLUMNS =
            "id, username, password, role, failed_attempts, previous_role, last_attempt_at, last_attempt_status";

    private final SQLite storage;
    private final String dummyHash = PasswordHashes.hash(new char[0]);

    public Authentication(SQLite storage) throws SQLException {
        this.storage = storage;
        initializeAccounts();
    }

    public LoginResult signIn(String username, char[] password) throws SQLException {
        return transaction(connection -> {
            Account account = validUsername(username) ? findByUsername(connection, username) : null;
            boolean matches = password.length > 0 && password.length <= MAX_PASSWORD_LENGTH
                    && PasswordHashes.matches(password, account == null ? dummyHash : account.password);
            String time = Instant.now().toString();

            if (account == null || !account.isActive() || !matches) {
                recordFailure(connection, account, time);
                audit(connection, "LOGIN_FAILURE", auditUsername(username), "Sign-in denied.", time);
                return null;
            }

            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE users SET failed_attempts = 0, last_attempt_at = ?, last_attempt_status = ? WHERE id = ?")) {
                update.setString(1, time);
                update.setString(2, "Success");
                update.setInt(3, account.id);
                update.executeUpdate();
            }
            audit(connection, "LOGIN_SUCCESS", account.username, "Signed in.", time);
            return new LoginResult(new SignedInUser(account),
                    account.lastAttemptAt, account.lastAttemptStatus);
        });
    }

    public String register(String username, char[] password, char[] confirmation) throws SQLException {
        return transaction(connection -> {
            String error = validUsername(username)
                    ? passwordError(password, confirmation)
                    : "Use 1 to 32 letters or digits for the username.";
            if (error == null && findByUsername(connection, username) != null) {
                error = "That username is unavailable.";
            }
            String time = Instant.now().toString();
            if (error != null) {
                audit(connection, "VALIDATION_FAILURE", auditUsername(username), "Registration rejected.", time);
                return error;
            }
            storage.insertUser(connection, username, PasswordHashes.hash(password), CLIENT);
            audit(connection, "REGISTRATION", username, "Client account registered.", time);
            return null;
        });
    }

    public int currentRole(SignedInUser session) throws SQLException {
        if (session == null) {
            return DISABLED;
        }
        try (Connection connection = storage.openConnection();
                PreparedStatement query = connection.prepareStatement("SELECT role FROM users WHERE id = ?")) {
            query.setInt(1, session.id);
            try (ResultSet result = query.executeQuery()) {
                int role = result.next() ? result.getInt("role") : DISABLED;
                return role >= CLIENT && role <= ADMIN ? role : DISABLED;
            }
        }
    }

    public String changePassword(SignedInUser session, String targetUsername, char[] currentPassword,
            char[] password, char[] confirmation) throws SQLException {
        return transaction(connection -> {
            if (!verifyAdmin(connection, session, currentPassword)) {
                return "Administrator verification failed.";
            }

            String time = Instant.now().toString();
            String error = passwordError(password, confirmation);
            if (error != null) {
                audit(connection, "VALIDATION_FAILURE", session.username, "Password change rejected.", time);
                return error;
            }
            Account target = findByUsername(connection, targetUsername);
            if (target == null) {
                return "The selected account is unavailable.";
            }

            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE users SET password = ?, failed_attempts = 0 WHERE id = ?")) {
                update.setString(1, PasswordHashes.hash(password));
                update.setInt(2, target.id);
                update.executeUpdate();
            }
            audit(connection, "PASSWORD_CHANGE", session.username, "Changed password for " + target.username + ".", time);
            return null;
        });
    }

    public String setDisabled(SignedInUser session, String targetUsername, boolean disabled, char[] currentPassword)
            throws SQLException {
        return transaction(connection -> {
            if (!verifyAdmin(connection, session, currentPassword)) {
                return "Administrator verification failed.";
            }

            Account target = findByUsername(connection, targetUsername);
            if (target == null || target.id == session.id || (disabled ? !target.isActive() : target.role != DISABLED)) {
                return "The selected account cannot be updated.";
            }
            int restoredRole = target.previousRole >= CLIENT && target.previousRole <= ADMIN
                    ? target.previousRole : CLIENT;
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE users SET role = ?, locked = ?, previous_role = ?, failed_attempts = 0 WHERE id = ?")) {
                update.setInt(1, disabled ? DISABLED : restoredRole);
                update.setInt(2, disabled ? 1 : 0);
                if (disabled) {
                    update.setInt(3, target.role);
                } else {
                    update.setNull(3, java.sql.Types.INTEGER);
                }
                update.setInt(4, target.id);
                update.executeUpdate();
            }
            audit(connection, disabled ? "ACCOUNT_DISABLED" : "ACCOUNT_REENABLED", session.username,
                    "Updated sign-in access for " + target.username + ".", Instant.now().toString());
            return null;
        });
    }

    public String changeRole(SignedInUser session, String targetUsername, int newRole, char[] currentPassword)
            throws SQLException {
        return transaction(connection -> {
            if (!verifyAdmin(connection, session, currentPassword)) {
                return "Administrator verification failed.";
            }
            String time = Instant.now().toString();
            if (newRole < CLIENT || newRole > ADMIN) {
                audit(connection, "VALIDATION_FAILURE", session.username, "Role change rejected.", time);
                return "Choose a role from 2 to 5.";
            }
            Account target = findByUsername(connection, targetUsername);
            if (target == null || target.id == session.id || !target.isActive()) {
                return "The selected account cannot be updated.";
            }
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE users SET role = ?, previous_role = NULL WHERE id = ?")) {
                update.setInt(1, newRole);
                update.setInt(2, target.id);
                update.executeUpdate();
            }
            audit(connection, "ROLE_CHANGE", session.username,
                    "Changed role for " + target.username + " from " + target.role + " to " + newRole + ".", time);
            return null;
        });
    }

    public String deleteUser(SignedInUser session, String targetUsername, char[] currentPassword)
            throws SQLException {
        return transaction(connection -> {
            if (!verifyAdmin(connection, session, currentPassword)) {
                return "Administrator verification failed.";
            }
            Account target = findByUsername(connection, targetUsername);
            if (target == null || target.id == session.id) {
                return "The selected account cannot be deleted.";
            }
            try (PreparedStatement delete = connection.prepareStatement("DELETE FROM users WHERE id = ?")) {
                delete.setInt(1, target.id);
                delete.executeUpdate();
            }
            audit(connection, "ACCOUNT_DELETED", session.username,
                    "Deleted account " + target.username + ".", Instant.now().toString());
            return null;
        });
    }

    private boolean verifyAdmin(Connection connection, SignedInUser session, char[] password) throws SQLException {
        Account account = session == null ? null : findById(connection, session.id);
        String time = Instant.now().toString();
        if (account == null || account.role != ADMIN) {
            audit(connection, "ACCESS_DENIED", session == null ? "(signed out)" : session.username,
                    "Administrative account action denied.", time);
            return false;
        }
        boolean matches = password.length > 0 && password.length <= MAX_PASSWORD_LENGTH
                && PasswordHashes.matches(password, account.password);
        audit(connection, matches ? "REAUTH_SUCCESS" : "REAUTH_FAILURE",
                account.username, "Administrator password verification.", time);
        return matches;
    }

    private void recordFailure(Connection connection, Account account, String time) throws SQLException {
        if (account == null) {
            return;
        }
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE users SET last_attempt_at = ?, last_attempt_status = ? WHERE id = ?")) {
            update.setString(1, time);
            update.setString(2, "Failure");
            update.setInt(3, account.id);
            update.executeUpdate();
        }
        if (!account.isActive()) {
            return;
        }
        if (account.failedAttempts >= MAX_FAILURES - 1) {
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE users SET failed_attempts = ?, previous_role = role, role = ?, locked = 1 WHERE id = ?")) {
                update.setInt(1, MAX_FAILURES);
                update.setInt(2, DISABLED);
                update.setInt(3, account.id);
                update.executeUpdate();
            }
            audit(connection, "ACCOUNT_LOCKED", account.username, "Disabled after five consecutive failures.", time);
        } else {
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE users SET failed_attempts = ? WHERE id = ?")) {
                update.setInt(1, account.failedAttempts + 1);
                update.setInt(2, account.id);
                update.executeUpdate();
            }
        }
    }

    private void initializeAccounts() throws SQLException {
        transaction(connection -> {
            try (PreparedStatement secureDelete = connection.prepareStatement("PRAGMA secure_delete = ON")) {
                secureDelete.execute();
            }
            Set<String> columns = new HashSet<>();
            try (PreparedStatement query = connection.prepareStatement("PRAGMA table_info(users)");
                    ResultSet result = query.executeQuery()) {
                while (result.next()) {
                    columns.add(result.getString("name"));
                }
            }
            addColumn(connection, columns, "failed_attempts", "INTEGER NOT NULL DEFAULT 0");
            addColumn(connection, columns, "previous_role", "INTEGER");
            addColumn(connection, columns, "last_attempt_at", "TEXT");
            addColumn(connection, columns, "last_attempt_status", "TEXT");
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE users SET previous_role = role, role = 1 WHERE locked = 1 AND role BETWEEN 2 AND 5")) {
                update.executeUpdate();
            }

            List<Account> legacy = new ArrayList<>();
            try (PreparedStatement query = connection.prepareStatement("SELECT " + ACCOUNT_COLUMNS + " FROM users");
                    ResultSet result = query.executeQuery()) {
                while (result.next()) {
                    Account account = new Account(result);
                    if (!PasswordHashes.isEncoded(account.password)) {
                        legacy.add(account);
                    }
                }
            }
            try (PreparedStatement update = connection.prepareStatement("UPDATE users SET password = ? WHERE id = ?")) {
                for (Account account : legacy) {
                    char[] password = account.password.toCharArray();
                    try {
                        update.setString(1, PasswordHashes.hash(password));
                        update.setInt(2, account.id);
                        update.executeUpdate();
                    } finally {
                        Arrays.fill(password, '\0');
                    }
                }
            }
            return null;
        });
    }

    private static void addColumn(Connection connection, Set<String> columns, String name, String definition)
            throws SQLException {
        if (!columns.contains(name)) {
            // Column names and types here are application constants because SQL parameters bind values only.
            try (PreparedStatement update = connection.prepareStatement("ALTER TABLE users ADD COLUMN " + name + " " + definition)) {
                update.executeUpdate();
            }
        }
    }

    private static Account findByUsername(Connection connection, String username) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT " + ACCOUNT_COLUMNS + " FROM users WHERE username = ?")) {
            query.setString(1, username);
            try (ResultSet result = query.executeQuery()) {
                return result.next() ? new Account(result) : null;
            }
        }
    }

    private static Account findById(Connection connection, int id) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT " + ACCOUNT_COLUMNS + " FROM users WHERE id = ?")) {
            query.setInt(1, id);
            try (ResultSet result = query.executeQuery()) {
                return result.next() ? new Account(result) : null;
            }
        }
    }

    private static void audit(Connection connection, String event, String username, String description, String time)
            throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO logs(event, username, desc, timestamp) VALUES (?, ?, ?, ?)")) {
            insert.setString(1, event);
            insert.setString(2, username);
            insert.setString(3, description);
            insert.setString(4, time);
            insert.executeUpdate();
        }
    }

    private <T> T transaction(SqlOperation<T> operation) throws SQLException {
        try (Connection connection = storage.openAuthWriteConnection()) {
            connection.setAutoCommit(false);
            try {
                T result = operation.run(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            }
        }
    }

    private static boolean validUsername(String username) {
        return username != null && USERNAME.matcher(username).matches();
    }

    private static String auditUsername(String username) {
        return validUsername(username) ? username : "(invalid username)";
    }

    private static String passwordError(char[] password, char[] confirmation) {
        if (password.length < MIN_PASSWORD_LENGTH || password.length > MAX_PASSWORD_LENGTH) {
            return "Use 12 to 64 characters for the password.";
        }
        boolean upper = false;
        boolean lower = false;
        boolean digit = false;
        boolean symbol = false;
        for (int index = 0; index < password.length;) {
            int character = Character.codePointAt(password, index, password.length);
            upper |= Character.isUpperCase(character);
            lower |= Character.isLowerCase(character);
            digit |= Character.isDigit(character);
            symbol |= !Character.isLetterOrDigit(character) && !Character.isWhitespace(character)
                    && !Character.isISOControl(character);
            index += Character.charCount(character);
        }
        if (!(upper && lower && digit && symbol)) {
            return "Include an uppercase letter, a lowercase letter, a digit, and a symbol.";
        }
        return Arrays.equals(password, confirmation) ? null : "The passwords do not match.";
    }

    @FunctionalInterface
    private interface SqlOperation<T> {
        T run(Connection connection) throws SQLException;
    }

    private static final class Account {
        private final int id;
        private final String username;
        private final String password;
        private final int role;
        private final int failedAttempts;
        private final int previousRole;
        private final String lastAttemptAt;
        private final String lastAttemptStatus;

        private Account(ResultSet result) throws SQLException {
            id = result.getInt("id");
            username = result.getString("username");
            password = result.getString("password");
            role = result.getInt("role");
            failedAttempts = result.getInt("failed_attempts");
            previousRole = result.getInt("previous_role");
            lastAttemptAt = result.getString("last_attempt_at");
            lastAttemptStatus = result.getString("last_attempt_status");
        }

        private boolean isActive() {
            return role >= CLIENT && role <= ADMIN;
        }
    }

    public static final class SignedInUser {
        private final int id;
        private final String username;
        private final int role;

        private SignedInUser(Account account) {
            id = account.id;
            username = account.username;
            role = account.role;
        }

        public int getId() {
            return id;
        }

        public String getUsername() {
            return username;
        }

        public int getRole() {
            return role;
        }
    }

    public static final class LoginResult {
        private final SignedInUser user;
        private final String previousAttemptAt;
        private final String previousAttemptStatus;

        private LoginResult(SignedInUser user, String previousAttemptAt, String previousAttemptStatus) {
            this.user = user;
            this.previousAttemptAt = previousAttemptAt;
            this.previousAttemptStatus = previousAttemptStatus;
        }

        public SignedInUser getUser() {
            return user;
        }

        public String getPreviousAttemptAt() {
            return previousAttemptAt;
        }

        public String getPreviousAttemptStatus() {
            return previousAttemptStatus;
        }
    }
}