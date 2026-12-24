package io.panas.drive;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;

final class Index implements AutoCloseable {
    record Baseline(String revision, String fingerprint) {
    }

    private final Connection connection;

    Index(Path file) throws IOException {
        try {
            connection = DriverManager.getConnection("jdbc:sqlite:" + file);
            try (Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA journal_mode=WAL");
                statement.execute("PRAGMA synchronous=FULL");
                statement.execute("CREATE TABLE IF NOT EXISTS metadata (key TEXT PRIMARY KEY, value TEXT NOT NULL)");
                statement.execute("""
                        CREATE TABLE IF NOT EXISTS remote (
                          path TEXT PRIMARY KEY, id TEXT NOT NULL, revision TEXT NOT NULL,
                          size INTEGER NOT NULL, modified INTEGER NOT NULL, directory INTEGER NOT NULL)
                        """);
                statement.execute("""
                        CREATE TABLE IF NOT EXISTS fingerprints (
                          path TEXT PRIMARY KEY, signature TEXT NOT NULL, digest TEXT NOT NULL)
                        """);
                statement.execute("""
                        CREATE TABLE IF NOT EXISTS baseline (
                          path TEXT PRIMARY KEY, revision TEXT NOT NULL, fingerprint TEXT NOT NULL)
                        """);
            } catch (SQLException ex) {
                connection.close();
                throw ex;
            }
        } catch (SQLException ex) {
            throw failure(ex);
        }
    }

    String value(String key) throws IOException {
        try (PreparedStatement query = connection.prepareStatement("SELECT value FROM metadata WHERE key=?")) {
            query.setString(1, key);
            try (ResultSet result = query.executeQuery()) {
                return result.next() ? result.getString(1) : "";
            }
        } catch (SQLException ex) {
            throw failure(ex);
        }
    }

    void value(String key, String value) throws IOException {
        execute("INSERT OR REPLACE INTO metadata VALUES (?, ?)", key, value);
    }

    Map<String, Entry> remoteEntries() throws IOException {
        Map<String, Entry> entries = new LinkedHashMap<>();
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT * FROM remote ORDER BY path")) {
            while (result.next()) {
                Entry entry = new Entry(result.getString(1), result.getString(2), result.getString(3),
                        result.getLong(4), result.getLong(5), result.getBoolean(6), false);
                entries.put(entry.path(), entry);
            }
            return entries;
        } catch (SQLException ex) {
            throw failure(ex);
        }
    }

    void savePage(Page page, boolean reset) throws IOException {
        try {
            connection.setAutoCommit(false);
            if (reset) {
                execute("DELETE FROM remote");
            }
            for (Entry entry : page.changes()) {
                if (entry.deleted()) {
                    removeRemote(entry.path());
                } else {
                    putRemote(entry);
                }
            }
            value("cursor", page.cursor());
            connection.commit();
        } catch (SQLException | IOException ex) {
            try {
                connection.rollback();
            } catch (SQLException rollbackFailure) {
                ex.addSuppressed(rollbackFailure);
            }
            throw failure(ex);
        } finally {
            try {
                connection.setAutoCommit(true);
            } catch (SQLException ex) {
                throw failure(ex);
            }
        }
    }

    void putRemote(Entry entry) throws IOException {
        execute("INSERT OR REPLACE INTO remote VALUES (?, ?, ?, ?, ?, ?)",
                entry.path(), entry.id(), entry.revision(), entry.size(), entry.modifiedNs(), entry.directory());
    }

    void removeRemote(String path) throws IOException {
        execute("DELETE FROM remote WHERE path=?", path);
    }

    Map<String, LocalFiles.Fingerprint> fingerprints() throws IOException {
        Map<String, LocalFiles.Fingerprint> result = new LinkedHashMap<>();
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT * FROM fingerprints")) {
            while (rows.next()) {
                result.put(rows.getString(1), new LocalFiles.Fingerprint(rows.getString(2), rows.getString(3)));
            }
            return result;
        } catch (SQLException ex) {
            throw failure(ex);
        }
    }

    void fingerprints(Map<String, LocalFiles.Fingerprint> previous, Map<String, LocalFiles.Fingerprint> scanned)
            throws IOException {
        try {
            connection.setAutoCommit(false);
            try (PreparedStatement replace = connection.prepareStatement("INSERT OR REPLACE INTO fingerprints VALUES (?, ?, ?)");
                 PreparedStatement delete = connection.prepareStatement("DELETE FROM fingerprints WHERE path=?")) {
                for (Map.Entry<String, LocalFiles.Fingerprint> row : scanned.entrySet()) {
                    if (!row.getValue().equals(previous.get(row.getKey()))) {
                        replace.setString(1, row.getKey());
                        replace.setString(2, row.getValue().signature());
                        replace.setString(3, row.getValue().digest());
                        replace.addBatch();
                    }
                }
                for (String path : previous.keySet()) {
                    if (!scanned.containsKey(path)) {
                        delete.setString(1, path);
                        delete.addBatch();
                    }
                }
                replace.executeBatch();
                delete.executeBatch();
            }
            connection.commit();
        } catch (SQLException ex) {
            try {
                connection.rollback();
            } catch (SQLException rollbackFailure) {
                ex.addSuppressed(rollbackFailure);
            }
            throw failure(ex);
        } finally {
            try {
                connection.setAutoCommit(true);
            } catch (SQLException ex) {
                throw failure(ex);
            }
        }
    }

    Map<String, Baseline> baselines() throws IOException {
        Map<String, Baseline> entries = new LinkedHashMap<>();
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT * FROM baseline ORDER BY path")) {
            while (result.next()) {
                entries.put(result.getString(1), new Baseline(result.getString(2), result.getString(3)));
            }
            return entries;
        } catch (SQLException ex) {
            throw failure(ex);
        }
    }

    void baseline(String path, String revision, String fingerprint) throws IOException {
        execute("INSERT OR REPLACE INTO baseline VALUES (?, ?, ?)", path, revision, fingerprint);
    }

    void forget(String path) throws IOException {
        execute("DELETE FROM baseline WHERE path=?", path);
    }

    private void execute(String sql, Object... args) throws IOException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                statement.setObject(i + 1, args[i]);
            }
            statement.executeUpdate();
        } catch (SQLException ex) {
            throw failure(ex);
        }
    }

    private static IOException failure(Exception ex) {
        return new IOException("Unable to update the Drive index", ex);
    }

    @Override
    public void close() throws IOException {
        try {
            connection.close();
        } catch (SQLException ex) {
            throw failure(ex);
        }
    }
}
