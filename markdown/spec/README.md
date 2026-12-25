# Markdown AI 调用契约（spec）

这一层解决的是"AI 怎么可靠地调用 Markdown 库"，而不是再写一份解析器。17 个语言目录按同一份契约对齐：后端只负责产出/消费 JSON IR 和实现工具语义，模型只面对可序列化、可预览、可回滚的工具调用。

## 文件

| 文件 | 作用 |
|---|---|
| `json-ir.schema.json` | JSON Schema 2020-12，定义跨语言统一的 IR 节点、属性、位置与文档元信息。 |
| `tools.json` | 工具清单：8 个工具的 `inputSchema` / `outputSchema`、annotations、稳定错误码、一致性要求。 |
| `example.json` | 一份可校验的示例文档 + 三次工具调用示例，包含正确的 SHA-256、偏移与 patch。 |

## 关键约定

**IR**
- 节点只有 7 个 core 字段：`type` / `stableId` / `attrs` / `value` / `children` / `sourcePos` / `data`。后端私有数据只能放 `data`，且键名以 `x_` 开头。
- `sourcePos.end` 是开区间；`line`/`column` 从 1 起，column 按 Unicode 标量计数；`offset` 是 0 起算的 UTF-8 字节偏移。
- `stableId` 由服务端分配且跨 patch 稳定，客户端当不透明字符串处理。JSON Pointer 更精确，stableId 更能抵抗兄弟节点插入。
- `meta.sourceSha256` 让后端确认 patch 基于同一份源码；`supportsRoundTrip=false` 的后端必须声明，不能假装无损。

**工具**
- 最小集 7 个：`md_parse` / `md_query` / `md_apply_patch` / `md_commit` / `md_validate` / `md_render` / `md_extract`；`md_list_flavors` 为可选的能力协商工具。
- 用 `docId + version` 代替会话句柄，version 不匹配返回 `VERSION_CONFLICT`，模型重新 query 后重放。
- `md_apply_patch` 默认 `dryRun=true`，返回 unified diff；`md_commit` 才写文件且 `destructiveHint=true`。
- patch 是替代 `modify(ast)` 回调的声明式 DSL：`insert` / `replace` / `delete` / `move` / `setAttrs`。顺序应用，每个 patch 看到前一个的结果。
- 默认不返回整棵 AST：`includeFullIr=false` + `md_query(depth)` + 分页游标。
- 错误只使用 `errors` 中的稳定领域码，`isError=true` 的文本和 `structuredContent.hint` 同时给出，让模型能自我修正。

## 一致性校验

后端接入时至少跑这三项：

1. 用 `example.json` 的 `source` 生成 IR，与本文件逐字段比对（`node.data` 和 `backend` 除外）。
2. 用 `json-ir.schema.json` 校验所有 IR 输出；同一批语料在 17 个后端产出相同 IR。
3. 用 `tools.json` 的 7 个最小工具跑一遍 "parse → query → patch(dryRun) → patch → commit → validate → render"，确认错误码与 diff 一致。

## 待办

契约已定，后端尚未接入。下一步可选一个参考后端（建议 Rust/comrak 或 Kotlin/JetBrains markdown）实现上述工具语义，并把其余 16 个目录的骨架注释改为指向本契约。
