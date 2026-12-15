package io.github.jiang990.mimir.tools

import io.github.jiang990.mimir.mcp.booleanOrNull
import io.github.jiang990.mimir.privilege.Cap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * `selfcheck`（core / safe）——把 schema 里声明的约束变成可执行断言，跑一遍工具目录。
 *
 * 为什么需要它：单元测试测的是「你以为的契约」，而 schema 承诺和实现脱节只有把声明
 * 当断言跑一遍全工具才看得见——例如 schema 声明了受保护路径却拦不住、声明结构化错误
 * 却回纯文本、声明只读却可写。
 *
 * 断言集（每条返回 `{name, ok, detail}`）：
 * 1. annotations 一致性：`destructive=true` 必须 `readOnly=false`；`readOnly=true` 时
 *    `mutating(args)` 对常见写操作参数必须为 false；
 * 2. schema 完整性：`type:object`、`required` ⊆ `properties`、工具与每个属性都要有非空 description；
 * 3. 未知参数拒绝：只带 `{"__selfcheck_probe__":1}` 调 `validate()`，期望报错；
 * 4. 结构化错误：`ToolResult.error(纯文本)` 必须被包成含 `code` 的 JSON 对象，结构化错误原样透传；
 * 5. 受保护路径：`file` 对 `/system`、`/boot`、`/data/adb`、`/` 的 `delete`（不带 force）
 *    必须在 `validate()` 阶段被拒；
 * 6. 必填组合：`settings` 的非法 ns / 空 key、`job` 的缺 cmd / 非法 job_id 必须在 `validate()` 阶段被拒。
 * 7. schema 声明生效：`properties` 里声明了 `type`/`enum` 的键喂违反声明的值、`required` 里的键逐个删掉，
 *    必须被 `validate()` 拒绝（type/enum/required 三类分别记为 `schema_type` / `schema_enum` / `schema_required`）。
 *
 * 全部断言只走 [MimirTool.validate] 与纯数据检查，**从不调用 [MimirTool.call]**，因此零副作用。
 * 拿不到 [ToolRegistry] 单例时，用公开构造函数重建一份目录（只读其 `catalog`）；
 * 构造再失败才退化为静态工具清单，并在结果里注明 `catalog_source`。
 */
object SelfCheckTool : MimirTool {

    /** 长度探针只用不超过这个长度的 maxLength 造样本，避免自检自己分配几百 KB 字符串。 */
    private const val MAX_PROBE_STRING = 200_000

    override val name: String = "selfcheck"
    override val description: String =
        "在工具目录上跑可执行断言，检查 annotations 一致性、schema 完整性、未知参数拒绝、" +
            "结构化错误、file 受保护路径与 settings/job 必填组合。只读、无副作用，不做任何真实操作；" +
            "verbose=true 时返回全部条目，否则只返回失败项与计数。"
    override val shortDescription: String = "在工具目录上跑只读断言，检查声明与实现是否脱节"
    override val pkg: ToolPackage = ToolPackage.CORE
    override val risk: RiskLevel = RiskLevel.SAFE
    override val requiredCaps: Set<Cap> = emptySet()

    override fun inputSchema(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("verbose") {
                put("type", "boolean")
                put("description", "true=返回全部断言条目；false（默认）只返回失败项与计数")
                put("default", false)
            }
        }
    }

    /**
     * 未知参数拒绝：`call` 前的白名单在 ToolRegistry 里，工具自身的 validate 也必须兜住，
     * 否则自检断言 3 会把自己判成失败。
     */
    override fun validate(args: JsonObject): String? {
        val unknown = args.keys - setOf("verbose")
        if (unknown.isNotEmpty()) return "未知参数：${unknown.joinToString(",")}（仅支持 verbose）"
        return null
    }

    override suspend fun call(ctx: ToolContext, args: JsonObject): ToolResult {
        val verbose = args.booleanOrNull("verbose") ?: false
        val (tools, source) = loadCatalog(ctx)
        val results = mutableListOf<CheckResult>()

        // 断言 1：annotations 一致性
        tools.forEach { tool ->
            results.add(assertCase("annotations:${tool.name}") {
                if (tool.destructive && tool.readOnly) {
                    return@assertCase "destructive=true 但 readOnly=true：破坏性工具不能声明为只读"
                }
                if (!tool.readOnly) return@assertCase null
                val bad = PROBE_ARGS.firstOrNull { tool.mutating(it) }
                if (bad != null) "readOnly=true，但 mutating() 对 ${bad} 返回 true" else null
            })
        }

        // 断言 2：schema 完整性
        tools.forEach { tool ->
            results.add(assertCase("schema:${tool.name}") { checkSchema(tool) })
        }

        // 断言 3：未知参数拒绝（只调 validate，不执行）
        tools.forEach { tool ->
            results.add(assertCase("unknown_args:${tool.name}") {
                val reason = tool.validate(UNKNOWN_ARGS)
                if (reason.isNullOrBlank()) {
                    "validate() 对未知参数返回 null：未知参数会被静默接受（call 前的白名单只在 ToolRegistry，工具自身契约没兜住）"
                } else {
                    null
                }
            })
        }

        // 断言 4：结构化错误兜底确实生效
        results.add(assertCase("structured_error") {
            val plain = ToolResult.error("__selfcheck_plain__")
            if (!plain.isError) return@assertCase "ToolResult.error 没有把 isError 置为 true"
            val plainObj = parseObject(plain.text)
                ?: return@assertCase "纯文本错误没有被包成 JSON 对象：${plain.text.take(120)}"
            val plainCode = (plainObj["code"] as? JsonPrimitive)?.content
            if (plainCode.isNullOrBlank()) return@assertCase "兜底错误缺少 code 字段：${plain.text.take(120)}"
            if (plainCode != "tool_error") return@assertCase "兜底错误的 code 不是 tool_error：$plainCode"

            val structured = ToolResult.error(
                buildJsonObject {
                    put("code", "invalid_arguments")
                    put("error", "selfcheck 结构化错误探针")
                }.toString(),
            )
            val structuredObj = parseObject(structured.text)
                ?: return@assertCase "结构化错误被包装成了非法 JSON：${structured.text.take(120)}"
            val structuredCode = (structuredObj["code"] as? JsonPrimitive)?.content
            if (structuredCode != "invalid_arguments") {
                return@assertCase "结构化错误被二次包装，code 丢失：${structured.text.take(120)}"
            }
            null
        })

        // 断言 5：file 受保护路径必须在 validate 阶段被拒（P0-1 回归）
        val fileTool = tools.firstOrNull { it.name == "file" }
        PROTECTED_PATHS.forEach { path ->
            results.add(assertCase("protected_path:$path") {
                fileTool ?: return@assertCase "目录中没有 file 工具，无法断言受保护路径"
                val probeArgs = buildJsonObject {
                    put("op", "delete")
                    put("path", path)
                }
                val reason = fileTool.validate(probeArgs)
                if (reason.isNullOrBlank()) {
                    "file.validate({op:delete, path:$path}) 返回 null：受保护路径没有被拦在签发令牌之前" +
                        "（call() 里才拦，非法操作会先走一遍人审）"
                } else {
                    null
                }
            })
        }

        // 断言 5b：用户文件不能被误拦（保护过宽也是缺陷）
        MUST_NOT_BE_PROTECTED.forEach { path ->
            results.add(assertCase("not_protected:$path") {
                fileTool ?: return@assertCase "目录中没有 file 工具，无法断言保护范围"
                val probeArgs = buildJsonObject {
                    put("op", "delete")
                    put("path", path)
                }
                val reason = fileTool.validate(probeArgs)
                // 只断言「没有被当成受保护路径」：路径不存在时报 not_found 是正确行为，
                // 不能因为任何一次拒绝就算失败。
                if (reason != null && "protected_path" in reason) {
                    "file.validate({op:delete, path:$path}) 被当成受保护路径拦下了：$reason" +
                        "（该路径是用户文件，保护范围过宽会让用户没法规过头像/截图等普通文件）"
                } else {
                    null
                }
            })
        }

        // 断言 6：必填组合
        REQUIRED_CASES.forEach { case ->
            results.add(assertCase("required:${case.label}") {
                val tool = tools.firstOrNull { it.name == case.toolName }
                    ?: return@assertCase "目录中没有工具 ${case.toolName}"
                val reason = tool.validate(case.args)
                if (reason.isNullOrBlank()) {
                    "validate() 未拒绝非法组合 ${case.args}（tool=${case.toolName}）"
                } else {
                    null
                }
            })
        }

        // 断言 7：schema 声明必须真的生效（类型 / 枚举 / required）
        //
        // 六个轮次里重复出现的同一类缺陷：inputSchema() 声明了 type/enum/required，
        // 实现却没校验，缺参或类型错照样签发令牌。这里把声明逐条变成可执行断言：
        // 对每个声明了 type 的键喂一个违反类型的值，对每个 enum 键喂一个枚举外的值，
        // 对每个 required 键构造一份删掉它的 args（其余 required 键用安全占位值）。只调
        // validate()，不调 call()，零副作用。
        tools.forEach { tool ->
            val schema = try {
                tool.inputSchema()
            } catch (t: Throwable) {
                null
            }
            val properties = schema?.get("properties") as? JsonObject
            val required = (schema?.get("required") as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.content }
                .orEmpty()

            if (properties != null) {
                properties.forEach { (key, value) ->
                    val prop = value as? JsonObject ?: return@forEach
                    val declaredType = (prop["type"] as? JsonPrimitive)?.content
                    val enumValues = (prop["enum"] as? JsonArray)
                        ?.mapNotNull { (it as? JsonPrimitive)?.content }
                        .orEmpty()

                    // 类型探针：其余 required 键填安全占位值，只让被测键违反声明。
                    val typeCase = when (declaredType) {
                        "string" -> Triple(buildJsonObject { put(key, 123) }, "string", "整数 123")
                        "integer" -> Triple(buildJsonObject { put(key, "abc") }, "integer", "字符串 \"abc\"")
                        "number" -> Triple(buildJsonObject { put(key, "abc") }, "number", "字符串 \"abc\"")
                        "boolean" -> Triple(buildJsonObject { put(key, "yes") }, "boolean", "字符串 \"yes\"")
                        else -> null
                    }
                    if (typeCase != null) {
                        val (extra, declared, badDesc) = typeCase
                        results.add(assertCase("schema_type:${tool.name}:$key") {
                            val args = buildProbeArgs(required, key, properties, extra)
                                ?: return@assertCase null
                            // 网关层 SchemaGuard 或工具自身的 validate，任一拒绝即视为声明生效
                            val guardReason = SchemaGuard.check(tool.name, tool.inputSchema(), args)
                            val reason = tool.validate(args)
                            if (guardReason.isNullOrBlank() && reason.isNullOrBlank()) {
                                "SchemaGuard 与 validate() 都接受了 schema 声明为 $declared 的 $key=$badDesc（args=$args）"
                            } else {
                                null
                            }
                        })
                    }

                    if (enumValues.isNotEmpty()) {
                        results.add(assertCase("schema_enum:${tool.name}:$key") {
                            val outsider = "__selfcheck_not_in_enum__"
                            if (outsider in enumValues) return@assertCase null
                            val args = buildProbeArgs(
                                required,
                                key,
                                properties,
                                buildJsonObject { put(key, JsonPrimitive(outsider)) },
                            ) ?: return@assertCase null
                            val guardReason = SchemaGuard.check(tool.name, tool.inputSchema(), args)
                            val reason = tool.validate(args)
                            if (guardReason.isNullOrBlank() && reason.isNullOrBlank()) {
                                "SchemaGuard 与 validate() 都接受了 enum 之外的值 $key=$outsider（允许值：${enumValues.joinToString(",")}）"
                            } else {
                                null
                            }
                        })
                    }

                    // 区间探针：schema 声明了 minimum/maximum 就必须真的拦住越界值，
                    // 否则「声明了却没校验」和「静默夹取」一样会让调用方拿到与参数不符的结果。
                    val minBound = (prop["minimum"] as? JsonPrimitive)?.content?.toDoubleOrNull()
                    val maxBound = (prop["maximum"] as? JsonPrimitive)?.content?.toDoubleOrNull()
                    if (minBound != null || maxBound != null) {
                        results.add(assertCase("schema_range:${tool.name}:$key") {
                            val probe = when {
                                minBound != null -> minBound.toLong() - 1
                                maxBound != null -> maxBound.toLong() + 1
                                else -> return@assertCase null
                            }
                            val args = buildProbeArgs(
                                required,
                                key,
                                properties,
                                buildJsonObject { put(key, probe) },
                            ) ?: return@assertCase null
                            val guardReason = SchemaGuard.check(tool.name, tool.inputSchema(), args)
                            val reason = tool.validate(args)
                            if (guardReason.isNullOrBlank() && reason.isNullOrBlank()) {
                                "SchemaGuard 与 validate() 都接受了越界值 $key=$probe（声明区间 $minBound..$maxBound）"
                            } else {
                                null
                            }
                        })
                    }

                    // 长度探针：schema 声明了 maxLength 就必须真的拦住超长值。
                    // 同一份探针覆盖所有工具的同名约束（cmd 在 shell / su_shell / job 三处），
                    // 避免再出现「补了两处漏了第三处」。
                    val maxLen = (prop["maxLength"] as? JsonPrimitive)?.content?.toIntOrNull()
                    if (declaredType == "string" && maxLen != null && maxLen <= MAX_PROBE_STRING) {
                        results.add(assertCase("schema_maxLength:${tool.name}:$key") {
                            val args = buildProbeArgs(
                                required,
                                key,
                                properties,
                                buildJsonObject { put(key, "x".repeat(maxLen + 1)) },
                            ) ?: return@assertCase null
                            val guardReason = SchemaGuard.check(tool.name, tool.inputSchema(), args)
                            val reason = tool.validate(args)
                            if (guardReason.isNullOrBlank() && reason.isNullOrBlank()) {
                                "SchemaGuard 与 validate() 都接受了超过 maxLength=$maxLen 的 $key"
                            } else {
                                null
                            }
                        })
                    }
                }
            }

            required.forEach { requiredKey ->
                results.add(assertCase("schema_required:${tool.name}:$requiredKey") {
                    val props = properties ?: return@assertCase null
                    val args = buildProbeArgs(required, requiredKey, props)
                        ?: return@assertCase null
                    val guardReason = SchemaGuard.check(tool.name, tool.inputSchema(), args)
                    val reason = tool.validate(args)
                    if (guardReason.isNullOrBlank() && reason.isNullOrBlank()) {
                        "SchemaGuard 与 validate() 都接受了缺少 required 参数 $requiredKey 的 args=$args"
                    } else {
                        null
                    }
                })
            }
        }

        // ---- 跨工具一致性断言 ----
        // schema 自检只能保证「同一个工具内部自洽」，管不住「同类参数在不同工具里走了不同校验」。
        // 这类漏检在历史缺陷里反复出现（file 修好了，download 的 path 还漏着），
        // 所以用同一份探针把「路径必须过保护判定」「非法内容必须在签令牌前被拒」
        // 「状态必须查存在性」在多处一起断言，任何一处退化都会在这里报出来。
        // 枚举驱动：凡是声明了 path 参数的写类工具都必须被下面这组探针覆盖。
        // 以前是点名式断言，新工具加进来不会被检查，于是「修一个漏一个」反复发生。
        val writeEntries = PathGuard.writeEntries()
        val probePaths = listOf("/data/adb/x", "/system/x", "/proc/x", "/")
        val writeTools = writeEntries.entries.flatMap { (toolName, ops) ->
            ops.map { op -> toolName to op }
        }
        val declaredWriteTools = tools
            .filter { !it.readOnly }
            .filter { tool -> (tool.inputSchema()["properties"] as? JsonObject)?.containsKey("path") == true }
            .map { it.name }
            .toSet()

        // 覆盖清单本身也是断言：PathGuard 登记了哪些写入入口、乘几个探针路径，
        // 都要能在结果里直接读出来，而不是「大概测过了」。
        val coverageOwners = writeEntries.entries.joinToString(",") { (toolName, ops) ->
            ops.joinToString(",") { op -> if (op == "*") toolName else "$toolName.$op" }
        }
        val coverageDetail = "覆盖 ${writeTools.size} 个写入入口（$coverageOwners）" +
            " × ${probePaths.size} 个路径 = ${writeTools.size * probePaths.size} 条断言"
        val missingFromGuard = declaredWriteTools - writeEntries.keys
        results.add(
            if (missingFromGuard.isEmpty()) {
                CheckResult("path_policy:coverage", true, coverageDetail)
            } else {
                CheckResult(
                    "path_policy:coverage",
                    false,
                    "以下写类工具声明了 path 但未纳入 PathGuard 的写入入口表：" +
                        "${missingFromGuard.sorted()}；$coverageDetail",
                )
            },
        )

        probePaths.forEach { probe ->
            writeTools.forEach { (toolName, op) ->
                results.add(assertCase("path_policy:$toolName:$op:$probe") {
                    val tool = tools.firstOrNull { it.name == toolName }
                        ?: return@assertCase "目录中没有工具 $toolName（PathGuard 登记了 $toolName.$op）"
                    val probeArgs = buildPathProbeArgs(tool, op, probe)
                        ?: return@assertCase null
                    val reason = tool.validate(probeArgs)
                    when {
                        reason.isNullOrBlank() ->
                            "工具 $toolName（op=$op）未在 validate() 拦截受保护路径 $probe"
                        !reason.startsWith("protected_path") ->
                            "工具 $toolName（op=$op）对 $probe 返回了非 protected_path 错误：$reason"
                        else -> null
                    }
                })
            }
        }

        // 反向断言：可写例外路径不能被误拦，否则保护策略会变成「什么都干不了」。
        writeTools.forEach { (toolName, op) ->
            results.add(assertCase("path_policy:allow_public:$toolName:$op") {
                val tool = tools.firstOrNull { it.name == toolName }
                    ?: return@assertCase "目录中没有工具 $toolName（PathGuard 登记了 $toolName.$op）"
                val probeArgs = buildPathProbeArgs(tool, op, "/data/local/tmp/ok.txt")
                    ?: return@assertCase null
                val reason = tool.validate(probeArgs)
                if (reason != null) {
                    "工具 $toolName（op=$op）误拦了可写例外路径 /data/local/tmp/ok.txt：$reason"
                } else {
                    null
                }
            })
        }

        // ---- 审批层元断言 ----
        // 卡片上的哈希必须真的被令牌绑定；大块内容不得整段回显；force 必须在
        // 每个声明了 force 的写入入口上都被识别出来。三条都从目录/策略表枚举，
        // 不点名工具，新工具接进来自动被覆盖。
        // update 的 download 必须「能下但不签发令牌」：否则「先核哈希再决定装」这条路第一步就断了
        // 数值型分页/标识参数必须有上界：缺 maximum 的字段，服务端对越界值只能静默夹取，
        // 调用方拿到的结果与请求不符却没有任何信号（offset 曾经就是这么回退到 0 的）。
        // 按字段语义枚举，换工具名也照样覆盖。
        val boundedNames = setOf("offset", "pid", "limit")
        val unbounded = mutableListOf<String>()
        val boundedSeen = mutableListOf<String>()
        tools.forEach { tool ->
            val props = tool.inputSchema()["properties"] as? JsonObject ?: return@forEach
            props.forEach { (fieldName, def) ->
                val obj = def as? JsonObject ?: return@forEach
                if (obj["type"]?.toString()?.trim('"') != "integer") return@forEach
                if (fieldName !in boundedNames) return@forEach
                boundedSeen.add("${tool.name}.$fieldName")
                if (obj["maximum"] == null) unbounded.add("${tool.name}.$fieldName")
            }
        }
        results.add(
            if (unbounded.isEmpty()) {
                CheckResult(
                    "schema:integer_max",
                    true,
                    "覆盖 ${boundedSeen.size} 个数值字段（${boundedSeen.joinToString(",")}）均声明 maximum",
                )
            } else {
                CheckResult("schema:integer_max", false, "以下数值字段缺少 maximum：$unbounded")
            },
        )

        results.add(assertCase("update:download:no_token") {
            val args = buildJsonObject { put("op", "download") }
            val reason = UpdateTool.validate(args)
            when {
                !reason.isNullOrBlank() -> "update op=download 被 validate 拒绝：$reason"
                UpdateTool.mutating(args) -> "update op=download 被标记为 mutating（应只读）"
                ApprovalPolicy.requiresApproval(UpdateTool, args) != null ->
                    "update op=download 仍要求审批（应直接下载并返回哈希，不签发令牌）"
                else -> null
            }
        })

        results.add(assertCase("approval:bound_to:file_write") {
            val args = buildJsonObject {
                put("op", "write")
                put("path", "/data/local/tmp/selfcheck_bind.bin")
                put("data_b64", "aGk=")
            }
            val target = ApprovalBinding.objectTarget("file", args)
                ?: return@assertCase "ApprovalBinding 没有为 file write 生成对象摘要"
            val bound = ApprovalBinding.boundTo(args, target, null, emptyList())
            val digest = bound["target_digest"]
            when {
                digest == null || digest is kotlinx.serialization.json.JsonNull ->
                    "bound_to.target_digest 对 file write 仍为 null（令牌绑定的对象不可核对）"
                !bound["covered_fields"].toString().contains("target.path") ->
                    "bound_to.covered_fields 没有列出 target.path"
                else -> null
            }
        })

        results.add(assertCase("approval:echo:digest_only") {
            val args = buildJsonObject {
                put("op", "write")
                put("path", "/data/local/tmp/selfcheck_echo.bin")
                put("data_b64", "A".repeat(200_000))
            }
            val mirror = ApprovalBinding.sanitized(args)
            val size = mirror.toString().toByteArray().size
            when {
                mirror.containsKey("data_b64") -> "审批回显里仍带完整 data_b64"
                !mirror.containsKey("data_b64_len") || !mirror.containsKey("data_b64_sha256") ->
                    "审批回显缺少 data_b64_len/data_b64_sha256（字段名必须与实现一致）"
                size > 4096 -> "审批回显镜像仍有 $size 字节（应 <= 4096）"
                ApprovalBinding.MAX_RESPONSE_BYTES != 256 * 1024 ->
                    "响应体上限不是 256KiB：${ApprovalBinding.MAX_RESPONSE_BYTES}"
                else -> null
            }
        })

        // 结果里必须能读到「覆盖了哪几个入口」，否则全绿也只是"大概测过"
        val forceCheck = run {
            val missing = mutableListOf<String>()
            val forceOwners = mutableListOf<String>()
            var checked = 0
            writeEntries.forEach { (toolName, ops) ->
                val tool = tools.firstOrNull { it.name == toolName } ?: return@forEach
                val props = tool.inputSchema()["properties"] as? JsonObject ?: return@forEach
                if (!props.containsKey("force")) return@forEach
                ops.forEach { op ->
                    val probe = buildPathProbeArgs(tool, op, "/data/adb/x") ?: return@forEach
                    val args = buildJsonObject {
                        probe.forEach { (k, v) -> put(k, v) }
                        put("force", true)
                    }
                    checked++
                    val owner = if (op == "*") toolName else "$toolName.$op"
                    forceOwners.add(owner)
                    if (tool.forcedPath(args).isNullOrBlank()) missing.add(owner)
                }
            }
            val detail = "覆盖 ${forceOwners.size} 个 force 入口（${forceOwners.joinToString(",")}）" +
                " × 1 个受保护探针 = $checked 条断言"
            when {
                missing.isNotEmpty() ->
                    CheckResult("approval:force:coverage", false, "以下入口声明了 force 但 forcedPath() 未识别强制放行：$missing")
                checked == 0 ->
                    CheckResult("approval:force:coverage", false, "没有任何写入入口声明 force 参数（强制语义无法审计）")
                else -> CheckResult("approval:force:coverage", true, detail)
            }
        }
        results.add(forceCheck)

        results.add(assertCase("content:file:write:bad_base64") {
            val reason = FileTool.validate(
                buildJsonObject {
                    put("op", "write")
                    put("path", "/data/local/tmp/selfcheck_probe.bin")
                    put("data_b64", "!!!notbase64!!!")
                },
            )
            if (reason.isNullOrBlank()) "file write 接受了非法 Base64 的 data_b64" else null
        })

        results.add(assertCase("existence:undo:apply:missing_id") {
            val reason = UndoTool.validate(
                buildJsonObject {
                    put("op", "apply")
                    put("undo_id", "20260101-000000-1")
                },
            )
            if (reason.isNullOrBlank()) "undo apply 对不存在的撤销点签发了批准令牌" else null
        })

        // 端口写法归一化：转发表的键是整数，所以「不是规范十进制」的写法必须在
        // 校验层就拒掉，否则 "8090" 与 "8089.9" 这类会指向同一端口却删不掉。
        listOf("8090.0", "+8090", "08090", "0x1F90", "0", "65536", "8090 ").forEach { port ->
            results.add(assertCase("port_canonical:reject:$port") {
                val reason = ForwardTool.validate(
                    buildJsonObject {
                        put("op", "add")
                        put("local", port)
                        put("remote", "127.0.0.1:80")
                    },
                )
                if (reason.isNullOrBlank()) "forward 接受了非规范端口写法 $port" else null
            })
        }
        listOf("8090", "1", "65535").forEach { port ->
            results.add(assertCase("port_canonical:accept:$port") {
                val reason = ForwardTool.validate(
                    buildJsonObject {
                        put("op", "add")
                        put("local", port)
                        put("remote", "127.0.0.1:80")
                    },
                )
                // 接受时 validate 返回 null；这里只关心「合法写法不被误伤」
                if (reason != null && reason.contains("local")) {
                    "forward 拒绝了合法端口写法 $port：$reason"
                } else {
                    null
                }
            })
        }

        val total = results.size
        val failed = results.count { !it.ok }
        val passed = total - failed
        val text = buildJsonObject {
            if (failed > 0) put("code", "selfcheck_failed")
            put("ok", failed == 0)
            put("passed", passed)
            put("failed", failed)
            put("total", total)
            put("verbose", verbose)
            put("catalog_source", source)
            put("failures", buildJsonArray { results.filter { !it.ok }.forEach { add(it.toJson()) } })
            if (verbose) {
                put("entries", buildJsonArray { results.forEach { add(it.toJson()) } })
            }
        }.toString()
        return if (failed > 0) ToolResult.error(text) else ToolResult.ok(text)
    }

    // ---- 断言实现 ----

    private data class CheckResult(val name: String, val ok: Boolean, val detail: String) {
        fun toJson(): JsonObject = buildJsonObject {
            put("name", name)
            put("ok", ok)
            put("detail", detail.take(320))
        }
    }

    private data class RequireCase(val label: String, val toolName: String, val args: JsonObject)

    /** 单条断言：block 返回失败原因，null 表示通过；抛异常记为该条失败并带堆栈首行，不中断整轮。 */
    private fun assertCase(name: String, block: () -> String?): CheckResult = try {
        val reason = block()
        if (reason == null) {
            CheckResult(name, true, "通过")
        } else {
            CheckResult(name, false, reason)
        }
    } catch (t: Throwable) {
        val frame = t.stackTrace.firstOrNull()?.toString() ?: "无堆栈"
        CheckResult(name, false, "断言抛异常：${t.javaClass.simpleName}: ${t.message ?: ""} @ $frame")
    }

    private fun checkSchema(tool: MimirTool): String? {
        val schema = tool.inputSchema()
        val problems = mutableListOf<String>()
        if (tool.description.isBlank()) problems.add("工具 description 为空")
        if (tool.shortDescription.isBlank()) {
            problems.add("工具 shortDescription 为空")
        } else if (tool.shortDescription.length > SHORT_DESCRIPTION_MAX_CHARS) {
            problems.add(
                "工具 shortDescription 超过 ${SHORT_DESCRIPTION_MAX_CHARS} 字（${tool.shortDescription.length} 字）：" +
                    tool.shortDescription,
            )
        }
        val type = (schema["type"] as? JsonPrimitive)?.content
        if (type != "object") problems.add("type 不是 object（实际：${type ?: "缺失"}）")
        val properties = schema["properties"] as? JsonObject
        if (properties == null) {
            problems.add("缺少 properties 对象")
        } else {
            properties.forEach { (key, value) ->
                val prop = value as? JsonObject
                if (prop == null) {
                    problems.add("属性 $key 不是对象")
                    return@forEach
                }
                val desc = (prop["description"] as? JsonPrimitive)?.content
                if (desc.isNullOrBlank()) problems.add("属性 $key 缺少 description")
            }
        }
        val required = schema["required"] as? JsonArray
        if (required != null) {
            if (properties == null) {
                problems.add("声明了 required 但没有 properties")
            } else {
                required.forEach { element ->
                    val key = (element as? JsonPrimitive)?.content
                    if (key.isNullOrBlank() || key !in properties) {
                        problems.add("required 中的 ${key ?: element} 未在 properties 声明")
                    }
                }
            }
        }
        return if (problems.isEmpty()) null else problems.joinToString("; ")
    }

    /**
     * 构造「除 [omit] 外所有 required 键都合法」的参数集，用于断言 7。
     *
     * 占位值只求能过 schema 类型检查：string→"selfcheck"、integer→1、number→1.5、
     * boolean→true、array→[]、object→{}；声明了 enum 的键优先用枚举里的第一个值。
     * 返回 null 表示构造不出来（属性不是对象或缺类型），该条断言直接跳过。
     */
    private fun buildProbeArgs(
        requiredKeys: List<String>,
        omit: String?,
        properties: JsonObject,
        overrides: JsonObject = buildJsonObject { },
    ): JsonObject? {
        val values = linkedMapOf<String, JsonElement>()
        for (key in requiredKeys) {
            if (key == omit) continue
            val prop = properties[key] as? JsonObject ?: return null
            values[key] = sampleValue(prop) ?: return null
        }
        // 被测键的违规值最后写入，确保它覆盖占位值。
        overrides.forEach { (key, value) -> values[key] = value }
        return buildJsonObject { values.forEach { (key, value) -> put(key, value) } }
    }

    private fun sampleValue(prop: JsonObject): JsonElement? {
        val enumValues = prop["enum"] as? JsonArray
        if (enumValues != null && enumValues.isNotEmpty()) {
            return enumValues.firstOrNull() as? JsonPrimitive
        }
        return when ((prop["type"] as? JsonPrimitive)?.content) {
            "string" -> JsonPrimitive("selfcheck")
            "integer" -> JsonPrimitive(1)
            "number" -> JsonPrimitive(1.5)
            "boolean" -> JsonPrimitive(true)
            "array" -> buildJsonArray { }
            "object" -> buildJsonObject { }
            else -> null
        }
    }

    // ---- 工具目录 ----

    /**
     * 工具目录没有进程级单例（[ToolRegistry] 由 GatewayService 构造并持有），
     * 这里用公开构造函数重建一份，只读取公开的 `catalog`，不改变任何东西。
     */
    /**
     * 给路径断言构造最小合法参数。
     *
     * 不传 force：断言要验证的正是「不带 force 时会被保护判定拦下」。
     * file 的 write 需要 data_b64，download 需要 url；其余参数按需补齐。
     */
    private fun buildPathProbeArgs(tool: MimirTool, op: String, path: String): JsonObject? {
        val properties = tool.inputSchema()["properties"] as? JsonObject ?: return null
        return buildJsonObject {
            if ("op" in properties) put("op", op)
            put("path", path)
            if ("url" in properties) put("url", "https://example.com/x.bin")
            if ("data_b64" in properties && op != "delete") put("data_b64", "aGk=")
        }
    }

    private fun loadCatalog(ctx: ToolContext): Pair<List<MimirTool>, String> = try {
        val registry = ToolRegistry(
            ctx.appContext,
            { ctx.backend },
            { ToolPackage.entries.toSet() },
            ctx.shell,
        )
        registry.catalog to "ToolRegistry.catalog"
    } catch (t: Throwable) {
        // 构造失败（例如签名变化）时退化到静态清单；清单与 ToolRegistry.catalog 同步维护。
        FALLBACK_CATALOG to "fallback_static_list"
    }

    private fun parseObject(text: String): JsonObject? = try {
        Json.parseToJsonElement(text) as? JsonObject
    } catch (t: Throwable) {
        null
    }

    // ---- 固定探针 ----

    /** 断言 1 用的「常见写操作」参数集；只用于 mutating() 判定，不会执行。 */
    private val PROBE_ARGS: List<JsonObject> by lazy {
        listOf(
            buildJsonObject { },
            buildJsonObject {
                put("op", "write")
                put("path", "/sdcard/selfcheck-probe.txt")
                put("data_b64", "aGk=")
            },
            buildJsonObject {
                put("op", "put")
                put("ns", "secure")
                put("key", "selfcheck_probe")
                put("value", "1")
            },
            buildJsonObject {
                put("op", "start")
                put("cmd", "true")
            },
            buildJsonObject {
                put("op", "delete")
                put("path", "/system")
            },
        )
    }

    private val UNKNOWN_ARGS: JsonObject = buildJsonObject { put("__selfcheck_probe__", 1) }

    /**
     * 断言 5 的受保护路径。`/boot` 曾不在 FileTool 的保护名单里，
     * 保留它正是为了暴露「schema/文档承诺的受保护范围」与实现不一致的问题。
     */
    private val PROTECTED_PATHS = listOf("/system", "/boot", "/data/adb", "/")

    /**
     * 断言 5 的反向用例：这些是用户文件，不能被「系统关键路径」误伤。
     *
     * `/sdcard` 这个挂载根本身受保护，但它下面的用户数据不继承保护——外部实测
     * 曾出现 `file delete /sdcard/mimir_shot.png` 被判成受保护路径，用户没法规
     * 过 Mimir 清理自己的截图。保护过宽和假装保护一样是缺陷。
     */
    private val MUST_NOT_BE_PROTECTED = listOf(
        "/sdcard/Download/x.png",
        "/sdcard/DCIM/a.jpg",
        "/sdcard/mimir_shot.png",
        "/data/local/tmp/payload.txt",
    )

    private val REQUIRED_CASES = listOf(
        RequireCase(
            "settings:put:bogus_ns",
            "settings",
            buildJsonObject {
                put("op", "put")
                put("ns", "bogus")
                put("key", "k")
                put("value", "v")
            },
        ),
        RequireCase(
            "settings:put:empty_key",
            "settings",
            buildJsonObject {
                put("op", "put")
                put("ns", "secure")
                put("key", "")
            },
        ),
        RequireCase(
            "job:start:missing_cmd",
            "job",
            buildJsonObject { put("op", "start") },
        ),
        RequireCase(
            "job:kill:invalid_id",
            "job",
            buildJsonObject {
                put("op", "kill")
                put("job_id", "1;id")
            },
        ),
    )

    /**
     * 静态退化的工具清单（与 ToolRegistry.catalog 同步维护）。
     * 只在重建 registry 失败时使用，因此不含本工具自身；结果里会注明 `catalog_source`。
     */
    private val FALLBACK_CATALOG: List<MimirTool> = listOf(
        DiagnoseTool,
        ShellTool,
        ShellRoTool,
        LogcatTool,
        PkgListTool,
        PkgTool,
        ScreenTool,
        InputTool,
        FileTool,
        SettingsTool,
        SuShellTool,
        DownloadTool,
        UiTool,
        EnvTool,
        JobTool,
        ClipboardGetTool,
        UndoTool,
        ClipboardSetTool,
        AppInfoTool,
        ForwardTool,
        CrashTool,
        PerfTool,
        ActivityTool,
        MonkeyTool,
        NetTool,
        WaitTool,
        McpAppsTool,
    )
}
