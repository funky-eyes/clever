from pathlib import Path


def replace(path, old, new):
    p = Path(path)
    text = p.read_text()
    count = text.count(old)
    if count != 1:
        raise SystemExit(f"{path}: expected one replacement, found {count}")
    p.write_text(text.replace(old, new))


# Clever stores OpenAPI server base URLs without a trailing slash. Relative OAuth
# endpoints are nevertheless relative to that API base path, not to a file-like URI.
replace(
    "core/src/main/java/icu/funkye/clever/localcatalog/OpenApiToolImportService.java",
    "candidate = URI.create(baseUrl).resolve(candidate);",
    "candidate = URI.create(baseUrl.endsWith(\"/\") ? baseUrl : baseUrl + \"/\").resolve(candidate);")

# The server schema now has required descriptive/versioning columns. Keep this low-level
# association fixture valid instead of relying on obsolete id-only inserts.
replace(
    "core/src/test/java/icu/funkye/clever/registry/JdbcRegistryStoreRefreshTest.java",
    "s.executeUpdate(\"INSERT INTO clever_server(id) VALUES ('server-1')\");",
    "s.executeUpdate(\"INSERT INTO clever_server(id,name,tags_json,enabled,visibility,created_at,updated_at,version) \" +\n                    \"VALUES ('server-1','server','[]',TRUE,'PUBLIC',1,1,1)\");")
