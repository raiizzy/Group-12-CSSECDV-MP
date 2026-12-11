package Controller;

import Model.History;
import Model.Logs;
import Model.Product;
import Model.User;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Date;
import org.sqlite.SQLiteConfig;

public class SQLite {
    
    public int DEBUG_MODE = 0;
    String driverURL = "jdbc:sqlite:" + "database.db";

    public static final int MAX_USERNAME_LEN = 32;
    public static final int MAX_PRODUCT_NAME_LEN = 50;
    public static final int MAX_LOG_TEXT_LEN = 255;
    public static final int MAX_QUANTITY = 100_000;
    public static final double MAX_PRICE = 1_000_000.00;

    private static final java.util.regex.Pattern USERNAME_PATTERN =
            java.util.regex.Pattern.compile("[A-Za-z0-9_]{1,32}");
    private static final java.util.regex.Pattern PRODUCT_NAME_PATTERN =
            java.util.regex.Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9 ]*[A-Za-z0-9])?");
    private static final java.time.format.DateTimeFormatter AUDIT_TS_FMT =
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    public static String currentAuditTimestamp() {
        return java.time.LocalDateTime.now().format(AUDIT_TS_FMT);
    }

    public boolean isValidUsername(String username) {
        return username != null
                && username.length() <= MAX_USERNAME_LEN
                && USERNAME_PATTERN.matcher(username).matches();
    }

    public boolean isValidProductName(String name) {
        return name != null
                && name.length() <= MAX_PRODUCT_NAME_LEN
                && PRODUCT_NAME_PATTERN.matcher(name).matches();
    }

    public boolean isValidStock(int stock) {
        return stock >= 0 && stock <= MAX_QUANTITY;
    }

    public boolean isValidPurchaseQuantity(int qty) {
        return qty > 0 && qty <= MAX_QUANTITY;
    }

    public boolean isValidPrice(double price) {
        return !Double.isNaN(price)
                && !Double.isInfinite(price)
                && price > 0.0
                && price <= MAX_PRICE;
    }

    private String sanitizeAuditText(String raw, String fallback) {
        if (raw == null || raw.trim().isEmpty()) {
            return fallback;
        }
        String cleaned = raw.replaceAll("[\\r\\n]+", " ").trim();
        cleaned = cleaned.replaceAll("(?i)(password|passwd|pwd|hash|salt)\\s*[:=]\\s*\\S+", "[REDACTED]");
        if (cleaned.length() > MAX_LOG_TEXT_LEN) {
            cleaned = cleaned.substring(0, MAX_LOG_TEXT_LEN);
        }
        return cleaned;
    }

    public void logSecurityEvent(String event, String username, String description) {
        String safeEvent = sanitizeAuditText(event, "SECURITY_EVENT");
        String safeUser = isValidUsername(username) ? username : "UNKNOWN";
        String safeDesc = sanitizeAuditText(description, "Event recorded.");
        addLogs(safeEvent, safeUser, safeDesc, currentAuditTimestamp());
    }

    public void logValidationFailure(String username, String fieldOrAction, String reason) {
        String actor = username != null ? username : Authorization.currentUsername();
        logSecurityEvent("VALIDATION_FAILURE", actor,
                sanitizeAuditText(fieldOrAction, "Input") + ": " + sanitizeAuditText(reason, "Invalid input."));
    }

    public void logAuthOutcome(String username, boolean success, String detail) {
        String event = success ? "LOGIN_SUCCESS" : "LOGIN_FAILURE";
        logSecurityEvent(event, username,
                sanitizeAuditText(detail, success ? "Sign-in succeeded." : "Sign-in rejected."));
    }

    public void logAuthorizationDenial(String username, String actionOrResource) {
        String actor = username != null ? username : Authorization.currentUsername();
        logSecurityEvent("ACCESS_DENIED", actor,
                "Denied access to " + sanitizeAuditText(actionOrResource, "restricted resource") + ".");
    }

    Connection openConnection() throws SQLException {
        return DriverManager.getConnection(driverURL);
    }

    Connection openAuthWriteConnection() throws SQLException {
        SQLiteConfig config = new SQLiteConfig();
        config.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
        config.setBusyTimeout("5000");
        return DriverManager.getConnection(driverURL, config.toProperties());
    }

    void insertUser(Connection connection, String username, String encodedPassword, int role) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO users(username, password, role) VALUES (?, ?, ?)")) {
            statement.setString(1, username);
            statement.setString(2, encodedPassword);
            statement.setInt(3, role);
            statement.executeUpdate();
        }
    }

    private interface Work { void run(Connection connection) throws SQLException; }

    private void write(String failureMessage, Work work) {
        try (Connection connection = openAuthWriteConnection()) {
            connection.setAutoCommit(false);
            try {
                work.run(connection);
                connection.commit();
            } catch (SQLException | RuntimeException failure) {
                connection.rollback();
                throw failure;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException(failureMessage, failure);
        }
    }
    
    public void createNewDatabase() {
        try (Connection conn = DriverManager.getConnection(driverURL)) {
            if (conn != null) {
                DatabaseMetaData meta = conn.getMetaData();
                System.out.println("Database database.db created.");
            }
        } catch (Exception ex) {
        
        }
    }
    
    public void createHistoryTable() {
        String sql = "CREATE TABLE IF NOT EXISTS history ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT NOT NULL, name TEXT NOT NULL, "
                + "stock INTEGER DEFAULT 0, timestamp TEXT NOT NULL, unit_price REAL)";

        write("Unable to initialize purchase history.", connection -> {
            try (PreparedStatement create = connection.prepareStatement(sql)) {
                create.executeUpdate();
            }
            try (PreparedStatement schema = connection.prepareStatement("PRAGMA table_info(history)");
                    ResultSet columns = schema.executeQuery()) {
                while (columns.next()) {
                    if ("unit_price".equals(columns.getString("name"))) {
                        return;
                    }
                }
            }
            try (PreparedStatement alter = connection.prepareStatement(
                    "ALTER TABLE history ADD COLUMN unit_price REAL")) {
                alter.executeUpdate();
            }
        });
    }
    
    public void createLogsTable() {
        String sql = "CREATE TABLE IF NOT EXISTS logs (\n"
            + " id INTEGER PRIMARY KEY AUTOINCREMENT,\n"
            + " event TEXT NOT NULL,\n"
            + " username TEXT NOT NULL,\n"
            + " desc TEXT NOT NULL,\n"
            + " timestamp TEXT NOT NULL\n"
            + ");";

        try (Connection conn = DriverManager.getConnection(driverURL);
            Statement stmt = conn.createStatement()) {
            stmt.execute(sql);
            System.out.println("Table logs in database.db created.");
        } catch (Exception ex) {
    
        }
    }
     
    public void createProductTable() {
        String sql = "CREATE TABLE IF NOT EXISTS product (\n"
            + " id INTEGER PRIMARY KEY AUTOINCREMENT,\n"
            + " name TEXT NOT NULL UNIQUE,\n"
            + " stock INTEGER DEFAULT 0,\n"
            + " price REAL DEFAULT 0.00\n"
            + ");";

        try (Connection conn = DriverManager.getConnection(driverURL);
            Statement stmt = conn.createStatement()) {
            stmt.execute(sql);
            System.out.println("Table product in database.db created.");
        } catch (Exception ex) {
    
        }
    }
     
    public void createUserTable() {
        String sql = "CREATE TABLE IF NOT EXISTS users (\n"
            + " id INTEGER PRIMARY KEY AUTOINCREMENT,\n"
            + " username TEXT NOT NULL UNIQUE,\n"
            + " password TEXT NOT NULL,\n"
            + " role INTEGER DEFAULT 2,\n"
            + " locked INTEGER DEFAULT 0\n"
            + ");";

        try (Connection conn = DriverManager.getConnection(driverURL);
            Statement stmt = conn.createStatement()) {
            stmt.execute(sql);
            System.out.println("Table users in database.db created.");
        } catch (Exception ex) {
    
        }
    }
    
    public void dropHistoryTable() {
        String sql = "DROP TABLE IF EXISTS history;";

        try (Connection conn = DriverManager.getConnection(driverURL);
            Statement stmt = conn.createStatement()) {
            stmt.execute(sql);
            System.out.println("Table history in database.db dropped.");
        } catch (Exception ex) {
            
        }
    }
    
    public void dropLogsTable() {
        String sql = "DROP TABLE IF EXISTS logs;";

        try (Connection conn = DriverManager.getConnection(driverURL);
            Statement stmt = conn.createStatement()) {
            stmt.execute(sql);
            System.out.println("Table logs in database.db dropped.");
        } catch (Exception ex) {
            
        }
    }
    
    public void dropProductTable() {
        String sql = "DROP TABLE IF EXISTS product;";

        try (Connection conn = DriverManager.getConnection(driverURL);
            Statement stmt = conn.createStatement()) {
            stmt.execute(sql);
            System.out.println("Table product in database.db dropped.");
        } catch (Exception ex) {
            
        }
    }
    
    public void dropUserTable() {
        String sql = "DROP TABLE IF EXISTS users;";

        try (Connection conn = DriverManager.getConnection(driverURL);
            Statement stmt = conn.createStatement()) {
            stmt.execute(sql);
            System.out.println("Table users in database.db dropped.");
        } catch (Exception ex) {
            
        }
    }
    
    // Convert to a prepared statement like addProduct, or leave to your Data Validation teammate.
    public boolean addHistory(String username, String name, int stock, String timestamp) {
        if (!isValidUsername(username) || !isValidProductName(name) || !isValidPurchaseQuantity(stock)) {
            logValidationFailure(username, "History", "Invalid username, product name, or quantity.");
            return false;
        }
        String ts = (timestamp == null || timestamp.trim().isEmpty()) ? currentAuditTimestamp() : timestamp.trim();
        String sql = "INSERT INTO history(username, name, stock, timestamp) VALUES (?, ?, ?, ?)";
        try (Connection conn = openConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, username);
            stmt.setString(2, name);
            stmt.setInt(3, stock);
            stmt.setString(4, ts);
            return stmt.executeUpdate() > 0;
        } catch (SQLException ex) {
            return false;
        }
    }
    
    // Logging must never break the app, so failures here are swallowed silently.
    public void addLogs(String event, String username, String desc, String timestamp) {
        try (Connection conn = openConnection();
             PreparedStatement stmt = conn.prepareStatement(
                     "INSERT INTO logs(event, username, desc, timestamp) VALUES (?, ?, ?, ?)")) {
            stmt.setString(1, event);
            stmt.setString(2, username == null ? "unknown" : username);
            stmt.setString(3, desc);
            stmt.setString(4, timestamp);
            stmt.executeUpdate();
        } catch (Exception ignored) { }
    }
    
    // Seed-only (used by the commented sample data in Main). Not reachable from the UI.
    public void addProduct(String name, int stock, double price) {
        try (Connection conn = openConnection();
             PreparedStatement stmt = conn.prepareStatement("INSERT INTO product(name, stock, price) VALUES (?, ?, ?)")) {
            stmt.setString(1, name);
            stmt.setInt(2, stock);
            stmt.setDouble(3, price);
            stmt.executeUpdate();
        } catch (SQLException ignored) { }
    }

    public void insertProduct(String name, int stock, double price) {
        Authorization.require(Authorization.Permission.MANAGE_PRODUCTS);
        validateProductDetails(name, stock, price);
        write("Unable to add the product.", c -> {
            try (PreparedStatement s = c.prepareStatement("INSERT INTO product(name, stock, price) VALUES (?, ?, ?)")) {
                s.setString(1, name);
                s.setInt(2, stock);
                s.setDouble(3, price);
                s.executeUpdate();
            }
        });
    }

    public void updateProduct(String originalName, String name, int stock, double price) {
        Authorization.require(Authorization.Permission.MANAGE_PRODUCTS);
        validateProductDetails(name, stock, price);
        write("Unable to update the product.", c -> {
            try (PreparedStatement s = c.prepareStatement(
                    "UPDATE product SET name = ?, stock = ?, price = ? WHERE name = ?")) {
                s.setString(1, name);
                s.setInt(2, stock);
                s.setDouble(3, price);
                s.setString(4, originalName);
                s.executeUpdate();
            }
            // history stores the product name, so keep it in sync on rename
            try (PreparedStatement s = c.prepareStatement("UPDATE history SET name = ? WHERE name = ?")) {
                s.setString(1, name);
                s.setString(2, originalName);
                s.executeUpdate();
            }
        });
    }

    private void validateProductDetails(String name, int stock, double price) {
        if (!isValidProductName(name) || !isValidStock(stock) || !isValidPrice(price)) {
            logValidationFailure(Authorization.currentUsername(), "Product", "Invalid name, stock, or price.");
            throw new IllegalArgumentException("Invalid product details.");
        }
    }

    public void deleteProduct(String name) {
        Authorization.require(Authorization.Permission.MANAGE_PRODUCTS);
        write("Unable to delete the product.", c -> {
            try (PreparedStatement s = c.prepareStatement("DELETE FROM product WHERE name = ?")) {
                s.setString(1, name);
                s.executeUpdate();
            }
        });
    }

    /** Atomic: stock decrement and history row succeed together or not at all. */
    public boolean purchaseProduct(String productName, int quantity) {
        Authorization.require(Authorization.Permission.PURCHASE_PRODUCT);
        String username = Authorization.currentUsername();   // taken from the session, never from the UI
        if (username == null) {
            return false;
        }
        if (!isValidProductName(productName) || !isValidPurchaseQuantity(quantity)) {
            logValidationFailure(username, "Purchase", "Invalid product name or quantity.");
            return false;
        }
        boolean[] done = {false};
        write("Unable to complete the purchase.", c -> {
            int updated;
            try (PreparedStatement s = c.prepareStatement(
                    "UPDATE product SET stock = stock - ? WHERE name = ? AND stock >= ?")) {
                s.setInt(1, quantity);
                s.setString(2, productName);
                s.setInt(3, quantity);
                updated = s.executeUpdate();
            }
            if (updated != 1) {
                return;
            }
            try (PreparedStatement s = c.prepareStatement(
                    "INSERT INTO history(username, name, stock, timestamp, unit_price) "
                            + "SELECT ?, name, ?, ?, price FROM product WHERE name = ?")) {
                s.setString(1, username);
                s.setInt(2, quantity);
                s.setString(3, currentAuditTimestamp());
                s.setString(4, productName);
                if (s.executeUpdate() != 1) {
                    throw new SQLException("Purchase history row was not inserted.");
                }
            }
            done[0] = true;
        });
        return done[0];
    }

    public void addUser(String username, String password) {
        addUser(username, password, Authentication.CLIENT);
    }

    public ArrayList<History> getHistory() {
        Authorization.require(Authorization.Permission.VIEW_ALL_HISTORY);
        return queryHistory(null);
    }

    public ArrayList<History> getHistory(String username) {
        Authorization.require(Authorization.Permission.VIEW_OWN_HISTORY);
        if (username == null || !username.equals(Authorization.currentUsername())) {
            Authorization.logViolation(Authorization.currentUsername(), "another user's history");
            throw new SecurityException("Access denied");
        }
        return queryHistory(username);
    }

    private ArrayList<History> queryHistory(String username) {
        String sql = "SELECT id, username, name, stock, timestamp, unit_price FROM history"
                + (username == null ? "" : " WHERE username = ?");
        ArrayList<History> histories = new ArrayList<>();
        try (Connection connection = openConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            if (username != null) {
                statement.setString(1, username);
            }
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    histories.add(new History(result.getInt("id"), result.getString("username"),
                            result.getString("name"), result.getInt("stock"), result.getString("timestamp"),
                            result.getBigDecimal("unit_price")));
                }
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Unable to load purchase history.", failure);
        }
        return histories;
    }

    public ArrayList<Logs> getLogs() {
        Authorization.require(Authorization.Permission.VIEW_LOGS);
        ArrayList<Logs> logs = new ArrayList<>();
        try (Connection conn = openConnection();
             PreparedStatement stmt = conn.prepareStatement("SELECT id, event, username, desc, timestamp FROM logs");
             ResultSet rs = stmt.executeQuery()) {
            while (rs.next()) {
                logs.add(new Logs(rs.getInt("id"), rs.getString("event"), rs.getString("username"),
                        rs.getString("desc"), rs.getString("timestamp")));
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Unable to load logs.", failure);
        }
        return logs;
    }
    
    public ArrayList<Product> getProduct() {
        Authorization.require(Authorization.Permission.VIEW_PRODUCTS);
        ArrayList<Product> products = new ArrayList<>();
        try (Connection conn = openConnection();
             PreparedStatement stmt = conn.prepareStatement("SELECT id, name, stock, price FROM product");
             ResultSet rs = stmt.executeQuery()) {
            while (rs.next()) {
                products.add(new Product(rs.getInt("id"), rs.getString("name"),
                        rs.getInt("stock"), rs.getDouble("price")));
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Unable to load products.", failure);
        }
        return products;
    }

    // Returns null if the product does not exist.
    public Product getProduct(String name) {
        try (Connection conn = openConnection();
             PreparedStatement stmt = conn.prepareStatement("SELECT name, stock, price FROM product WHERE name = ?")) {
            stmt.setString(1, name);
            try (ResultSet rs = stmt.executeQuery()) {
                return rs.next() ? new Product(rs.getString("name"), rs.getInt("stock"), rs.getDouble("price")) : null;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Unable to load the product.", failure);
        }
    }
    
    public ArrayList<User> getUsers() {
        Authorization.require(Authorization.Permission.MANAGE_USERS);
        ArrayList<User> users = new ArrayList<>();
        try (Connection conn = openConnection();
             PreparedStatement stmt = conn.prepareStatement("SELECT id, username, role FROM users");
             ResultSet rs = stmt.executeQuery()) {
            while (rs.next()) {
                users.add(new User(rs.getInt("id"), rs.getString("username"), null, rs.getInt("role"),
                        rs.getInt("role") == Authentication.DISABLED ? 1 : 0));
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Unable to load users.", failure);
        }
        return users;
    }

    public void addUser(String username, String password, int role) {
        char[] characters = password.toCharArray();
        try (Connection connection = openConnection()) {
            insertUser(connection, username, PasswordHashes.hash(characters), role);
        } catch (SQLException failure) {
            throw new IllegalStateException("Unable to create account.", failure);
        } finally {
            java.util.Arrays.fill(characters, '\0');
        }
    }

    public void removeUser(String username) {
        Authorization.require(Authorization.Permission.MANAGE_USERS);
        write("Unable to delete the user.", c -> {
            try (PreparedStatement s = c.prepareStatement("DELETE FROM users WHERE username = ?")) {
                s.setString(1, username);
                s.executeUpdate();
            }
        });
    }
}