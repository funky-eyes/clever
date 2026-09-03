from pathlib import Path


def replace_once(path: str, old: str, new: str) -> None:
    p = Path(path)
    text = p.read_text()
    if text.count(old) != 1:
        raise SystemExit(f"expected exactly one generated fragment in {path}, found {text.count(old)}")
    p.write_text(text.replace(old, new, 1))


replace_once(
    "core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java",
    "        result.sort(java.util.Comparator.comparingInt(execution -> execution.runtime().priority())\n"
    "                .thenComparing(execution -> execution.runtime().name()));\n",
    "        result.sort(java.util.Comparator.<ToolExecution>comparingInt(\n"
    "                        execution -> execution.runtime().priority())\n"
    "                .thenComparing(execution -> execution.runtime().name()));\n",
)

replace_once(
    "core/src/main/java/icu/funkye/clever/plugins/ToolPluginBindingApi.java",
    "                JsonNode config = policy.get(\"config\");\n"
    "                if (config == null || !config.isObject()) throw new IllegalArgumentException(\"config must be a JSON object\");\n"
    "                String configJson = JSON.writeValueAsString(config);\n",
    "                JsonNode config = policy.get(\"config\");\n"
    "                if (config == null || !config.isObject()) throw new IllegalArgumentException(\"config must be a JSON object\");\n"
    "                List<String> validationErrors = plugins.validateToolBindingConfig(pluginId, config);\n"
    "                if (!validationErrors.isEmpty()) {\n"
    "                    throw new IllegalArgumentException(\"Invalid \" + pluginId + \" config: \"\n"
    "                            + String.join(\"; \", validationErrors));\n"
    "                }\n"
    "                String configJson = JSON.writeValueAsString(config);\n",
)
