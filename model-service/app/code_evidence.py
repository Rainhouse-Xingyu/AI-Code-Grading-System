"""Language-specific AST facts are evidence, never a keyword-derived grade.

No submitted code is executed. A successful parse proves syntax structure only;
the model must still judge correctness and the teacher's actual requirements.
"""
from collections import Counter
from importlib import import_module
from pathlib import PurePosixPath
import re
from typing import Any
from app.scoring_scope import ensure_scope

EXTENSIONS = {".java": "java", ".js": "javascript", ".mjs": "javascript", ".cjs": "javascript", ".py": "python", ".c": "c", ".h": "c", ".cpp": "cpp", ".cc": "cpp", ".cxx": "cpp", ".hpp": "cpp"}
LANGUAGES = ("java", "javascript", "python", "c", "cpp")
FACTS = {
    "java": {"variable": {"variable_declarator", "formal_parameter"}, "function": {"method_declaration", "constructor_declaration"}, "call": {"method_invocation"}, "condition": {"if_statement", "switch_expression"}, "loop": {"for_statement", "enhanced_for_statement", "while_statement", "do_statement"}, "array": {"array_creation_expression", "array_initializer"}, "object": {"object_creation_expression"}, "class": {"class_declaration", "interface_declaration"}, "exception": {"try_statement", "throw_statement"}},
    "javascript": {"variable": {"variable_declarator"}, "function": {"function_declaration", "function_expression", "arrow_function", "method_definition", "generator_function_declaration"}, "call": {"call_expression"}, "condition": {"if_statement", "switch_statement", "ternary_expression"}, "loop": {"for_statement", "for_in_statement", "while_statement", "do_statement"}, "array": {"array"}, "object": {"object", "new_expression"}, "class": {"class_declaration"}, "exception": {"try_statement", "throw_statement"}},
    "python": {"variable": {"assignment", "augmented_assignment", "named_expression"}, "function": {"function_definition", "lambda"}, "call": {"call"}, "condition": {"if_statement", "conditional_expression", "match_statement"}, "loop": {"for_statement", "while_statement", "list_comprehension", "dictionary_comprehension", "set_comprehension", "generator_expression"}, "array": {"list", "tuple", "list_comprehension"}, "collection": {"dictionary", "set", "dictionary_comprehension", "set_comprehension"}, "class": {"class_definition"}, "exception": {"try_statement", "raise_statement"}},
    "c": {"variable": {"declaration", "parameter_declaration"}, "function": {"function_definition"}, "call": {"call_expression"}, "condition": {"if_statement", "switch_statement", "conditional_expression"}, "loop": {"for_statement", "while_statement", "do_statement"}, "array": {"array_declarator", "initializer_list"}, "exception": set()},
    "cpp": {"variable": {"declaration", "parameter_declaration"}, "function": {"function_definition", "lambda_expression"}, "call": {"call_expression"}, "condition": {"if_statement", "switch_statement", "conditional_expression"}, "loop": {"for_statement", "for_range_loop", "while_statement", "do_statement"}, "array": {"array_declarator", "initializer_list"}, "class": {"class_specifier", "struct_specifier"}, "object": {"new_expression"}, "exception": {"try_statement", "throw_statement"}},
}
CONCEPT_NAMES = {"variable": "变量", "function": "函数/方法", "call": "调用", "condition": "条件结构", "loop": "循环", "array": "数组/序列", "collection": "集合", "object": "对象", "class": "类", "exception": "异常处理"}
SYNTAX = {"let", "const", "var", "for", "while", "do", "if", "switch", "return", "try", "catch", "throw", "def", "function", "class"}
MAX_FACTS_PER_FILE = 80


def check_citations(result: dict[str, Any], code_json: dict[str, Any], evidence: dict[str, Any]) -> None:
    """Flag impossible model citations without guessing a replacement or a penalty."""
    files = [item for item in code_json.get("file_tree", []) if isinstance(item, dict)]
    warnings = []
    for row in result.get("dimension_scores", []):
        comment = str(row.get("comment") or "")
        mentioned = [item for item in files if str(item.get("path", "")) in comment]
        if len(mentioned) != 1:
            continue
        file = mentioned[0]
        count = len(str(file.get("content") or "").splitlines())
        invalid = sorted({int(line) for line in re.findall(r"第\s*(\d+)\s*行", comment) if int(line) < 1 or int(line) > count})
        if invalid:
            reason = f"{row.get('name', '评分项')} 的评语引用第 {invalid} 行，超出 {file['path']} 的源码范围（共 {count} 行）；请以 AST 事实为依据复核引用位置。"
            warnings.append({"severity": "warning", "file": file["path"], "line": 1, "description": reason})
            row["evidence_review_required"] = True
            row["comment"] = comment + "\n引用位置待复核：" + reason
    if warnings:
        evidence["review_required"] = True
        evidence["citation_warnings"] = warnings
        evidence["report_markdown"] += "\n\n### 模型引用位置待复核\n\n" + "\n".join("- " + item["description"] for item in warnings)
        result.setdefault("issues", []).extend(warnings)
        result["report_markdown"] += "\n\n### 模型引用位置待复核\n\n" + "\n".join("- " + item["description"] for item in warnings)


def normalize_language(value: Any) -> str:
    text = str(value or "").strip().lower()
    return {"js": "javascript", "py": "python", "c++": "cpp", "自动识别": "auto"}.get(text, text)


def _parse(content: str, language: str):
    from tree_sitter import Language, Parser
    grammar = import_module(f"tree_sitter_{language}")
    parser = Parser(Language(grammar.language()))
    # Bad/incomplete source should not stall a grading worker.
    parser.timeout_micros = 250_000
    tree = parser.parse(content.encode("utf-8"))
    if tree is None:
        raise RuntimeError("AST parse timeout")
    return tree


def _nodes(root):
    stack = [root]
    while stack:
        node = stack.pop()
        yield node
        # Text in comments/strings must never count as syntax usage.
        if node.type not in {"comment", "line_comment", "block_comment", "string_content", "string_fragment", "escape_sequence", "character_literal"}:
            stack.extend(reversed(node.children))


def _analyze_file(item: dict[str, Any], declared: str) -> dict[str, Any]:
    path = str(item.get("path", "unknown"))
    content = str(item.get("content") or "")
    hint = EXTENSIONS.get(PurePosixPath(path).suffix.lower(), normalize_language(item.get("language")))
    if PurePosixPath(path).suffix.lower() == ".h" and (declared == "cpp" or item.get("language") == "cpp"):
        hint = "cpp"
    report = {"file": path, "language": hint or "unknown", "status": "unverified", "facts": [], "syntax": [], "concept_counts": {}}
    if not content.strip():
        report["reason"] = "空文件，无法验证知识点。"
        return report
    try:
        tree = _parse(content, hint) if hint in LANGUAGES else None
        # Ambiguous valid syntax follows the file's language; source-based
        # detection is used for missing/misleading extensions, never declaration alone.
        candidates = []
        if not item.get("language_locked") and (tree is None or tree.root_node.has_error):
            for language in LANGUAGES:
                candidate = _parse(content, language)
                if not candidate.root_node.has_error:
                    kinds = set().union(*FACTS[language].values())
                    count = sum(node.type in kinds for node in _nodes(candidate.root_node))
                    if count:
                        candidates.append((language, candidate))
            if len(candidates) == 1:
                hint, tree = candidates[0]
                report["language"] = hint
                report["language_source"] = "source_ast"
            elif len(candidates) > 1:
                report["candidate_languages"] = [language for language, _ in candidates]
                report["reason"] = "源码可由多种语言解析，无法唯一识别，请教师复核。"
                return report
        if tree is None or tree.root_node.has_error:
            report["reason"] = "AST 解析失败或语言暂不支持；未验证不等于知识点缺失。"
            return report
        if item.get("content_truncated") is True:
            report["reason"] = "源码已截断，无法完整验证。"
            return report
        report["status"] = "verified"
        report.setdefault("language_source", "extension_and_ast")
        report["language_mismatch"] = declared not in {"", "auto", "mixed", "unknown"} and hint != declared
        counts = Counter()
        syntax = set()
        # Facts are capped for prompts; all nodes still contribute to checks.
        for node in _nodes(tree.root_node):
            if not node.children and node.type in SYNTAX:
                syntax.add(node.type)
            for concept, kinds in FACTS[hint].items():
                if node.type in kinds:
                    counts[concept] += 1
                    if len(report["facts"]) < MAX_FACTS_PER_FILE:
                        report["facts"].append({"concept": concept, "node_type": node.type, "file": path, "line": node.start_point.row + 1, "end_line": node.end_point.row + 1})
        report["syntax"] = sorted(syntax)
        report["concept_counts"] = dict(counts)
        report["facts_truncated"] = sum(counts.values()) > len(report["facts"])
    except (ImportError, ValueError, RuntimeError, AttributeError) as exc:
        report["reason"] = f"AST 解析器不可用（{type(exc).__name__}），请结合源码复核。"
    return report


def analyze_code(code_json: dict[str, Any], rubric_json: dict[str, Any]) -> dict[str, Any]:
    code_json = ensure_scope(code_json, rubric_json)
    scope = code_json["scoring_scope"]
    declared = normalize_language(code_json.get("declared_language", code_json.get("language")))
    files = [_analyze_file(item, declared) for item in code_json.get("file_tree", []) if isinstance(item, dict)]
    verified = [item for item in files if item["status"] == "verified"]
    languages = sorted({item["language"] for item in verified})
    checks = []
    # Explicit machine-readable constraints are optional. Natural-language
    # requirements remain part of the model's rubric, with no guessed penalties.
    for dimension in rubric_json.get("dimensions", []):
        if not isinstance(dimension, dict):
            continue
        for requirement in dimension.get("syntax_requirements", []) or []:
            if not isinstance(requirement, dict):
                checks.append({"dimension": dimension.get("name"), "requirement": requirement, "status": "unverified", "reason": "语法约束格式无效。"})
                continue
            language = normalize_language(requirement.get("language"))
            binding = next((item for item in scope["dimension_scopes"] if item["name"] == dimension.get("name")), None)
            relevant = [item for item in files if (not language or item["language"] == language) and (binding is None or item["file"] in binding["scoring_files"])]
            known = [item for item in relevant if item["status"] == "verified"]
            syntax = set().union(*(set(item["syntax"]) for item in known))
            values = [requirement.get(key, []) for key in ("any_of", "all_of", "none_of")]
            valid = all(isinstance(value, list) and all(isinstance(token, str) for token in value) for value in values)
            any_of, all_of, none_of = (set(value) if valid else set() for value in values)
            supported = any_of | all_of | none_of
            matched = (not any_of or bool(any_of & syntax)) and all_of <= syntax and not (none_of & syntax)
            complete = bool(relevant) and len(known) == len(relevant)
            status = "satisfied" if matched else "violated"
            if not valid or not complete or not supported or not supported <= SYNTAX:
                status = "unverified"
            checks.append({"dimension": dimension.get("name"), "requirement": requirement, "status": status, "observed_syntax": sorted(syntax), "reason": "只验证明确的语法约束；使用是否正确仍由语义评分判断。同一要求只计一次扣分。"})
    lines = [scope["report_markdown"], "", "## 语言与 AST 规则证据", "", "证据用于辅助语义评分，不按关键词命中率计分，不与 AI 分数取平均。", ""]
    for item in files:
        lines.append(f"- {item['file']}：{item['language']}，{'AST 已解析' if item['status'] == 'verified' else '无法验证'}。")
        if item.get("reason"):
            lines.append(f"  - {item['reason']}")
        if item.get("language_mismatch"):
            lines.append(f"  - 与教师指定语言 {declared} 不符，请结合评分要求复核。")
        for fact in item["facts"][:12]:
            lines.append(f"  - {CONCEPT_NAMES[fact['concept']]}：第 {fact['line']} 行（{fact['node_type']}）。")
    for check in checks:
        lines.append(f"- {check['dimension']}：语法约束 {check['status']}，{check['requirement']}。")
    return {"version": "semantic-v1", "scoring_scope": scope, "scope_id": scope["scope_id"], "model_name": "language-ast-evidence", "model_source": "evidence", "declared_language": declared or "auto", "detected_languages": languages, "files": files, "checks": checks, "dimension_scores": [], "review_required": scope["review_required"] or not files or len(verified) != len(files) or any(item.get("language_mismatch") for item in files) or any(check["status"] != "satisfied" for check in checks), "report_markdown": "\n".join(lines)}


def compact_evidence_for_prompt(evidence: dict[str, Any]) -> dict[str, Any]:
    """Build a deduplicated prompt view of AST evidence without losing facts or lines.

    Omits nested scoring_scope, UI report_markdown, and per-fact repeated file paths
    while preserving version, detected languages, checks, status, syntax, concept_counts,
    and every AST fact (concept, node_type, line, and end_line when multi-line).
    """
    if not isinstance(evidence, dict):
        return {}
    compact_files = []
    for item in evidence.get("files") or []:
        if not isinstance(item, dict):
            continue
        grouped_lines: dict[tuple[str, str], list[int]] = {}
        grouped_spans: dict[tuple[str, str], set[str]] = {}
        for fact in item.get("facts") or []:
            if not isinstance(fact, dict):
                continue
            concept = str(fact.get("concept") or "")
            node_type = str(fact.get("node_type") or "")
            line = fact.get("line")
            end_line = fact.get("end_line")
            if isinstance(line, int):
                grouped_lines.setdefault((concept, node_type), []).append(line)
                if isinstance(end_line, int) and end_line != line:
                    grouped_spans.setdefault((concept, node_type), set()).add(f"{line}-{end_line}")
        compact_facts = []
        for (concept, node_type), lines in grouped_lines.items():
            entry: dict[str, Any] = {
                "concept": concept,
                "node_type": node_type,
                "lines": sorted(set(lines)),
            }
            spans = grouped_spans.get((concept, node_type))
            if spans:
                entry["spans"] = sorted(spans, key=lambda s: tuple(int(p) for p in s.split("-")))
            compact_facts.append(entry)
        file_view: dict[str, Any] = {
            "file": item.get("file"),
            "language": item.get("language"),
            "status": item.get("status"),
            "syntax": item.get("syntax") or [],
            "concept_counts": item.get("concept_counts") or {},
            "facts": compact_facts,
        }
        if item.get("reason"):
            file_view["reason"] = item["reason"]
        if item.get("language_mismatch"):
            file_view["language_mismatch"] = True
        if item.get("facts_truncated"):
            file_view["facts_truncated"] = True
        compact_files.append(file_view)

    compact_checks = []
    for check in evidence.get("checks") or []:
        if not isinstance(check, dict):
            continue
        compact_checks.append({
            "dimension": check.get("dimension"),
            "requirement": check.get("requirement"),
            "status": check.get("status"),
            "observed_syntax": check.get("observed_syntax") or [],
        })

    result: dict[str, Any] = {
        "version": evidence.get("version", "semantic-v1"),
        "declared_language": evidence.get("declared_language", "auto"),
        "detected_languages": evidence.get("detected_languages") or [],
        "review_required": bool(evidence.get("review_required")),
        "files": compact_files,
    }
    if compact_checks:
        result["checks"] = compact_checks
    return result
