from pathlib import Path

ROOT = Path('.')

service_path = ROOT / 'core/src/main/java/icu/funkye/clever/security/JdbcSecretReencryptionService.java'
service = service_path.read_text()
service = service.replace(
'''    public boolean rotationComplete() throws Exception {\n        return staleSecretCount() == 0;\n    }\n\n    /**\n     * Rewrites at most {@code maxRowsPerColumn} stale rows for each inventory column.\n''',
'''    /** True when no persisted envelope still requires migration to the active key. This alone is not a key-retirement gate. */\n    public boolean migrationComplete() throws Exception {\n        return staleSecretCount() == 0;\n    }\n\n    /**\n     * Explicit full integrity audit for retirement workflows. This is never run implicitly during startup.\n     * Every non-empty SecretCipher value must decrypt with the configured current+historical keyring.\n     */\n    public IntegrityReport verifyDecryptable() throws Exception {\n        long checked = 0;\n        try (Connection connection = dataSource.getConnection()) {\n            for (SecretColumn spec : INVENTORY) {\n                String keys = String.join(",", spec.keyColumns());\n                String sql = "SELECT " + keys + "," + spec.column() + " FROM " + spec.table()\n                        + " WHERE " + spec.column() + " IS NOT NULL AND " + spec.column() + "<>'' ORDER BY " + keys;\n                try (PreparedStatement ps = connection.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {\n                    while (rs.next()) {\n                        String encoded = rs.getString(spec.keyColumns().size() + 1);\n                        secretCipher.decrypt(encoded);\n                        checked = Math.addExact(checked, 1L);\n                    }\n                }\n            }\n        }\n        return new IntegrityReport(checked);\n    }\n\n    /**\n     * Rewrites at most {@code maxRowsPerColumn} stale rows for each inventory column.\n''', 1)
if 'public boolean migrationComplete()' not in service:
    raise SystemExit('service lifecycle insertion failed')
service = service.replace(
'''    public record RotationReport(long staleBefore, long scanned, long reencrypted, long conflicts, long staleAfter) {\n''',
'''    public record IntegrityReport(long encryptedValuesChecked) {\n        public IntegrityReport {\n            if (encryptedValuesChecked < 0) throw new IllegalArgumentException("encryptedValuesChecked must be non-negative");\n        }\n    }\n\n    public record RotationReport(long staleBefore, long scanned, long reencrypted, long conflicts, long staleAfter) {\n''', 1)
service_path.write_text(service)

test_path = ROOT / 'core/src/test/java/icu/funkye/clever/security/JdbcSecretReencryptionServiceTest.java'
test = test_path.read_text().replace('service.rotationComplete()', 'service.migrationComplete()')
needle = '''    @Test\n    void compareAndSwapDoesNotClobberAConcurrentCredentialWrite() throws Exception {\n'''
integrity_test = '''    @Test\n    void migrationCompletionDoesNotHideCorruptCurrentKeyEnvelopeFromIntegrityAudit() throws Exception {\n        DataSource ds = dataSource("secret-integrity");\n        SecretCipher rotated = SecretCipher.forTest(NEW, OLD);\n        migrateAndInsertPrincipal(ds);\n        insertGateway(ds, "gateway-1", rotated.currentEnvelopePrefix() + "!", null);\n\n        JdbcSecretReencryptionService service = new JdbcSecretReencryptionService(ds, rotated);\n        assertThat(service.staleSecretCount()).isZero();\n        assertThat(service.migrationComplete()).isTrue();\n        assertThatThrownBy(service::verifyDecryptable)\n                .isInstanceOf(IllegalArgumentException.class);\n    }\n\n'''
if needle not in test:
    raise SystemExit('test insertion point changed')
test = test.replace(needle, integrity_test + needle, 1)
# Validate happy-path integrity too.
test = test.replace(
'''        assertThat(report.complete()).isTrue();\n        assertThat(service.migrationComplete()).isTrue();\n\n        assertEncryptedValue''',
'''        assertThat(report.complete()).isTrue();\n        assertThat(service.migrationComplete()).isTrue();\n        assertThat(service.verifyDecryptable().encryptedValuesChecked()).isEqualTo(4);\n\n        assertEncryptedValue''', 1)
test_path.write_text(test)

cross_path = ROOT / 'core/src/test/java/icu/funkye/clever/persistence/JdbcCrossDatabaseIntegrationTest.java'
cross = cross_path.read_text()
cross = cross.replace(
'''import static org.assertj.core.api.Assertions.assertThat;\n\nimport java.io.PrintWriter;\n''',
'''import static org.assertj.core.api.Assertions.assertThat;\n\nimport icu.funkye.clever.security.JdbcSecretReencryptionService;\nimport icu.funkye.clever.security.SecretCipher;\nimport java.io.PrintWriter;\n''', 1)
cross = cross.replace(
'''import java.sql.Statement;\nimport java.util.UUID;\n''',
'''import java.sql.Statement;\nimport java.nio.charset.StandardCharsets;\nimport java.util.Base64;\nimport java.util.Optional;\nimport java.util.UUID;\n''', 1)
cross = cross.replace(
'''        String suffix = UUID.randomUUID().toString().replace("-", "");\n        String gatewayId = UUID.randomUUID().toString();\n        String resourceId = UUID.randomUUID().toString();\n''',
'''        String suffix = UUID.randomUUID().toString().replace("-", "");\n        String gatewayId = UUID.randomUUID().toString();\n        String userId = UUID.randomUUID().toString();\n        String resourceId = UUID.randomUUID().toString();\n        String encryptionKey = Base64.getEncoder().encodeToString(new byte[32]);\n        SecretCipher secretCipher = SecretCipher.fromBase64(Optional.of(encryptionKey));\n''', 1)
cross = cross.replace(
'''        try (Connection connection = dataSource.getConnection()) {\n            try (PreparedStatement gateway = connection.prepareStatement("""\n''',
'''        try (Connection connection = dataSource.getConnection()) {\n            try (PreparedStatement userRow = connection.prepareStatement("""\n                    INSERT INTO clever_user\n                    (id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version)\n                    VALUES (?,?,NULL,NULL,NULL,TRUE,FALSE,1,1,0)\n                    """)) {\n                userRow.setString(1, userId);\n                userRow.setString(2, "portable-user-" + suffix);\n                assertThat(userRow.executeUpdate()).isEqualTo(1);\n            }\n            try (PreparedStatement gateway = connection.prepareStatement("""\n''', 1)
cross = cross.replace(
'''                assertThat(gateway.executeUpdate()).isEqualTo(1);\n            }\n            try (PreparedStatement resource = connection.prepareStatement("""\n''',
'''                assertThat(gateway.executeUpdate()).isEqualTo(1);\n            }\n            try (PreparedStatement oauthToken = connection.prepareStatement("""\n                    INSERT INTO clever_oauth_token\n                    (gateway_id,user_id,issuer,access_token_enc,refresh_token_enc,token_type,expires_at,scopes_json,\n                     refresh_lease_id,refresh_lease_until,created_at,updated_at)\n                    VALUES (?,?,NULL,?,NULL,'Bearer',10000,'[]',NULL,NULL,1,1)\n                    """)) {\n                oauthToken.setString(1, gatewayId);\n                oauthToken.setString(2, userId);\n                oauthToken.setString(3, legacyV1(encryptionKey, "portable-access-secret"));\n                assertThat(oauthToken.executeUpdate()).isEqualTo(1);\n            }\n            try (PreparedStatement resource = connection.prepareStatement("""\n''', 1)
cross = cross.replace(
'''            try (PreparedStatement association = connection.prepareStatement(\n                    "INSERT INTO clever_server_entity(server_id,entity_type,entity_id) VALUES (?,?,?)")) {\n''',
'''            try (PreparedStatement association = connection.prepareStatement(\n                    "INSERT INTO clever_server_entity(server_id,entity_type,entity_id) VALUES (?,?,?)")) {\n''', 1)
# Insert real-engine re-encryption after writes and before finally.
marker = '''                assertThat(association.executeUpdate()).isEqualTo(1);\n            }\n        } finally {\n'''
replacement = '''                assertThat(association.executeUpdate()).isEqualTo(1);\n            }\n\n            JdbcSecretReencryptionService reencryption = new JdbcSecretReencryptionService(dataSource, secretCipher);\n            assertThat(reencryption.staleSecretCount()).isEqualTo(1);\n            JdbcSecretReencryptionService.RotationReport rotation = reencryption.reencryptBatch(32);\n            assertThat(rotation.reencrypted()).isEqualTo(1);\n            assertThat(rotation.conflicts()).isZero();\n            assertThat(rotation.staleAfter()).isZero();\n            assertThat(reencryption.migrationComplete()).isTrue();\n            assertThat(reencryption.verifyDecryptable().encryptedValuesChecked()).isGreaterThanOrEqualTo(1);\n            try (PreparedStatement verify = connection.prepareStatement(\n                    "SELECT access_token_enc FROM clever_oauth_token WHERE gateway_id=? AND user_id=?")) {\n                verify.setString(1, gatewayId);\n                verify.setString(2, userId);\n                try (ResultSet rs = verify.executeQuery()) {\n                    assertThat(rs.next()).isTrue();\n                    String encoded = rs.getString(1);\n                    assertThat(encoded).startsWith(secretCipher.currentEnvelopePrefix());\n                    assertThat(secretCipher.decrypt(encoded)).isEqualTo("portable-access-secret");\n                }\n            }\n        } finally {\n'''
if marker not in cross:
    raise SystemExit('cross-db insertion point changed')
cross = cross.replace(marker, replacement, 1)
# Cleanup user after gateway cascade removes OAuth token.
cross = cross.replace(
'''                try (PreparedStatement deleteGateway = connection.prepareStatement(\n                        "DELETE FROM clever_gateway WHERE id=?")) {\n                    deleteGateway.setString(1, gatewayId);\n                    deleteGateway.executeUpdate();\n                }\n''',
'''                try (PreparedStatement deleteGateway = connection.prepareStatement(\n                        "DELETE FROM clever_gateway WHERE id=?")) {\n                    deleteGateway.setString(1, gatewayId);\n                    deleteGateway.executeUpdate();\n                }\n                try (PreparedStatement deleteUser = connection.prepareStatement(\n                        "DELETE FROM clever_user WHERE id=?")) {\n                    deleteUser.setString(1, userId);\n                    deleteUser.executeUpdate();\n                }\n''', 1)
# Add deterministic legacy envelope helper before valueOrEmpty.
helper_marker = '''    private static String valueOrEmpty(String value) {\n'''
helper = '''    private static String legacyV1(String base64Key, String plaintext) throws Exception {\n        byte[] key = Base64.getDecoder().decode(base64Key);\n        byte[] nonce = new byte[] {0,1,2,3,4,5,6,7,8,9,10,11};\n        javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");\n        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, new javax.crypto.spec.SecretKeySpec(key, "AES"),\n                new javax.crypto.spec.GCMParameterSpec(128, nonce));\n        byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));\n        byte[] envelope = new byte[nonce.length + encrypted.length];\n        System.arraycopy(nonce, 0, envelope, 0, nonce.length);\n        System.arraycopy(encrypted, 0, envelope, nonce.length, encrypted.length);\n        return "v1:" + Base64.getUrlEncoder().withoutPadding().encodeToString(envelope);\n    }\n\n'''
if helper_marker not in cross:
    raise SystemExit('cross-db helper point changed')
cross = cross.replace(helper_marker, helper + helper_marker, 1)
cross_path.write_text(cross)

print('hardened re-encryption lifecycle with integrity audit and real-db exercise')
