# Adapter and inspection selector index

[Review](README.md) · [All resource schemas](schemas.md)

The write schema sets the vocabulary. A vendor name is independent of an adapter family. Each inspection selector links to its own implementation or migration note. The fixture links in those rows show the test surface available on Clever, including adjacent behavior where a matching selector is absent.

## Provider adapters

| Selector | Schema | Related checks |
| --- | --- | --- |
| `openai` | [provider_key](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/schemas/resources/provider_key.schema.json#L8) | [B03](checks-2-providers.md#b03) [H01](checks-2-providers.md#h01) [V01](checks-3-protocols.md#v01) |
| `anthropic` | [provider_key](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/schemas/resources/provider_key.schema.json#L9) | [B23](checks-2-providers.md#b23) [B24](checks-2-providers.md#b24) [B25](checks-2-providers.md#b25) |
| `bedrock` | [provider_key](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/schemas/resources/provider_key.schema.json#L10) | [B17](checks-2-providers.md#b17) [B18](checks-2-providers.md#b18) [B19](checks-2-providers.md#b19) |
| `vertex` | [provider_key](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/schemas/resources/provider_key.schema.json#L11) | [B20](checks-2-providers.md#b20) [B21](checks-2-providers.md#b21) [B22](checks-2-providers.md#b22) |
| `azure-openai` | [provider_key](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/schemas/resources/provider_key.schema.json#L12) | [B14](checks-2-providers.md#b14) [B15](checks-2-providers.md#b15) [B16](checks-2-providers.md#b16) |

## Inspection and compression

| Selector | Schema | Related checks |
| --- | --- | --- |
| `keyword` | [guardrail](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/schemas/resources/guardrail.schema.json#L414) | [G01](checks-4-policies.md#g01) |
| `pii` | [guardrail](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/schemas/resources/guardrail.schema.json#L1194) | [G02](checks-4-policies.md#g02) |
| `semantic` | [guardrail](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/schemas/resources/guardrail.schema.json#L1733) | [G03](checks-4-policies.md#g03) |
| `bedrock` | [guardrail](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/schemas/resources/guardrail.schema.json#L507) | [X01](checks-4-policies.md#x01) |
| `azure_content_safety` | [guardrail](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/schemas/resources/guardrail.schema.json#L605) | [X02](checks-4-policies.md#x02) |
| `azure_content_safety_text_moderation` | [guardrail](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/schemas/resources/guardrail.schema.json#L729) | [X03](checks-4-policies.md#x03) |
| `aliyun_text_moderation` | [guardrail](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/schemas/resources/guardrail.schema.json#L898) | [X04](checks-4-policies.md#x04) |
| `aliyun_ai_guardrail` | [guardrail](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/schemas/resources/guardrail.schema.json#L1046) | [X05](checks-4-policies.md#x05) |
| `lakera` | [guardrail](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/schemas/resources/guardrail.schema.json#L1282) | [C16](checks-1-baseline.md#c16) |
| `openai_moderation` | [guardrail](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/schemas/resources/guardrail.schema.json#L1399) | [C17](checks-1-baseline.md#c17) |
| `presidio` | [guardrail](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/schemas/resources/guardrail.schema.json#L1511) | [C18](checks-1-baseline.md#c18) |
| `custom` | [guardrail](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/schemas/resources/guardrail.schema.json#L1843) | [C15](checks-1-baseline.md#c15) [X07](checks-4-policies.md#x07) [X08](checks-4-policies.md#x08) [X09](checks-4-policies.md#x09) |
| `headroom` | [guardrail](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/schemas/resources/guardrail.schema.json#L1989) | [P14](checks-1-baseline.md#p14) [P15](checks-1-baseline.md#p15) [P16](checks-1-baseline.md#p16) [P17](checks-1-baseline.md#p17) [P18](checks-1-baseline.md#p18) [P19](checks-1-baseline.md#p19) [P20](checks-1-baseline.md#p20) [P21](checks-1-baseline.md#p21) |
