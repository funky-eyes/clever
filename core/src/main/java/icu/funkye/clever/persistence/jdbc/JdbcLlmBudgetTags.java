package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.llm.LlmBudgetTags;
import icu.funkye.clever.llm.LlmBudgetTags.Assignment;
import icu.funkye.clever.llm.LlmBudgetTags.Key;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmResourceTags;
import icu.funkye.clever.llm.LlmSpendStore;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.NoSuchElementException;

import static icu.funkye.clever.persistence.jdbc.JdbcLlmSpendStore.statement;

final class JdbcLlmBudgetTags {
    private static final String SELECT = "SELECT team_id,subject_key,version,tags FROM clever_llm_budget_tags";

    private JdbcLlmBudgetTags() {}

    static void verify(Connection c, Key key) throws SQLException {
        String team = key.team();
        var parts = key.subject().split("/", 2);
        String id = parts[1];
        switch (parts[0]) {
            case "team" -> {
                if (!team.equals(id)) throw new NoSuchElementException();
            }
            case "member" -> JdbcLlmConditionalBudgets.verifyMember(c, team, id);
            case "caller" -> JdbcLlmSpendStore.verifyCaller(c, team, LlmSpendStore.Scope.CALLER, id);
            case "model", "target" -> {
                String[] ids = id.split(":", 2);
                try (var s = statement(
                                c,
                                """
                    SELECT m.team_id,m.id,m.provider_id,f.provider_id FROM clever_llm_model m
                    LEFT JOIN clever_llm_fallback f ON m.team_id=f.team_id AND m.id=f.model_id
                    WHERE m.team_id=? AND m.id=?
                    """,
                                team,
                                ids[0]);
                        var r = s.executeQuery()) {
                    while (r.next()) {
                        if (team.equals(r.getString(1))
                                && ids[0].equals(r.getString(2))
                                && (ids.length == 1 || ids[1].equals(r.getString(3)) || ids[1].equals(r.getString(4))))
                            return;
                    }
                }
                throw new NoSuchElementException();
            }
            default -> throw new NoSuchElementException();
        }
    }

    static Assignment read(Connection c, Key key) throws SQLException {
        var rows = load(c, SELECT + " WHERE team_id=? AND subject_key=?", key.team(), key.subject());
        if (!rows.isEmpty() && !rows.containsKey(key)) throw new NoSuchElementException();
        return rows.getOrDefault(key, new Assignment(0, Map.of()));
    }

    static Map<Key, Assignment> snapshot(Connection c) throws SQLException {
        return load(c, SELECT + " WHERE tags IS NOT NULL");
    }

    static LlmRegistry.Model resolve(Connection c, String credential, LlmRegistry.Model model) throws SQLException {
        String team = model.teamId();
        var bindings = load(
                c,
                SELECT + " WHERE team_id=? AND tags IS NOT NULL AND subject_key IN (?,?,?,?,?)",
                team,
                "team/" + team,
                "member/" + model.selectedMemberId(),
                "caller/" + credential,
                "model/" + model.id(),
                "target/" + model.id() + ":" + model.providerId());
        return LlmBudgetTags.resolve(bindings, credential, model);
    }

    private static Map<Key, Assignment> load(Connection c, String sql, Object... args) throws SQLException {
        var result = new HashMap<Key, Assignment>();
        try (var s = statement(c, sql, args);
                var r = s.executeQuery()) {
            while (r.next()) {
                result.put(
                        new Key(r.getString(1), r.getString(2)),
                        new Assignment(r.getLong(3), LlmResourceTags.fromStorage(r.getString(4))));
            }
        }
        return result;
    }
}
