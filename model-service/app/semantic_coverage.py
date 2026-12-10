"""M04-01: AST-guided full-semantic source coverage selector (replaces fixed 100-line head truncation).

Design principles:
1. Small & medium projects (<= semantic_char_budget, default 96,000 chars) send 100% of in-scope
   student source untruncated (zero blind head-100 chopping!).
2. Large projects (> semantic_char_budget) segment each file into AST-backed semantic blocks
   (classes, interfaces, methods, constructors, functions) preserving exact 1-based original line
   numbers, prioritizing blocks linked to Rubric dimensions, AST facts, cross-file dependencies,
   and entry points — including code after line 100 and at EOF!
3. Never treat omitted code as unimplemented; always attach explicit `code_coverage` diagnostics
   (including `omitted_symbols`, `coverage_incomplete`, and `adaptive_batch_recommended`).
4. Strictly respects `scoring_scope` (never re-introduces excluded third-party or starter code).
"""

from __future__ import annotations

from copy import deepcopy
from pathlib import PurePosixPath
import re
from typing import Any

from app.code_evidence import EXTENSIONS, LANGUAGES, _parse, normalize_language

DEFAULT_SEMANTIC_BUDGET_CHARS = 96_000

BLOCK_NODE_TYPES: dict[str, set[str]] = {
    "java": {"method_declaration", "constructor_declaration", "class_declaration", "interface_declaration", "enum_declaration"},
    "javascript": {"function_declaration", "method_definition", "class_declaration", "lexical_declaration", "variable_declaration", "export_statement"},
    "python": {"function_definition", "class_definition", "decorated_definition"},
    "c": {"function_definition", "struct_specifier"},
    "cpp": {"function_definition", "class_specifier", "struct_specifier"},
}

METHOD_NODE_TYPES: set[str] = {
    "method_declaration",
    "constructor_declaration",
    "function_declaration",
    "method_definition",
    "function_definition",
    "decorated_definition",
}

TOKEN_RE = re.compile(r"[A-Za-z_][A-Za-z0-9_]{2,}|[\u4e00-\u9fff]{2,}")

# Maps Chinese/English rubric terms to typical source identifiers/keywords for relevance scoring only
# (NEVER used for keyword-based grading!).
CONCEPT_HINTS: dict[str, tuple[str, ...]] = {
    "异常": ("try", "catch", "throw", "throws", "exception", "error", "finally"),
    "集合": ("list", "arraylist", "map", "hashmap", "set", "hashset", "collection", "stream"),
    "数组": ("array", "[]", "length", "sort", "matrix"),
    "循环": ("for", "while", "foreach", "iterator", "loop"),
    "递归": ("recursive", "recurse", "dfs", "fib", "factorial"),
    "排序": ("sort", "quicksort", "mergesort", "bubblesort", "compare", "comparator"),
    "查找": ("search", "binary", "find", "lookup", "index"),
    "文件": ("file", "stream", "reader", "writer", "buffered", "path", "io", "json"),
    "线程": ("thread", "runnable", "executor", "synchronized", "lock", "concurrent", "async"),
    "并发": ("thread", "executor", "synchronized", "lock", "atomic", "future", "queue"),
    "数据库": ("jdbc", "sql", "connection", "preparedstatement", "mapper", "repository", "dao"),
    "网络": ("socket", "http", "server", "client", "url", "request", "response", "controller"),
    "继承": ("extends", "super", "override", "abstract"),
    "多态": ("implements", "interface", "override", "abstract", "virtual"),
    "封装": ("private", "protected", "getter", "setter", "get", "set"),
    "接口": ("interface", "implements", "controller", "service", "api"),
    "泛型": ("<", ">", "generic", "t>"),
    "正则": ("regex", "pattern", "matcher"),
    "测试": ("test", "assert", "verify"),
}


def _extract_symbol_name(node: Any, source_bytes: bytes) -> str:
    name_node = node.child_by_field_name("name")
    if name_node is not None:
        return source_bytes[name_node.start_byte:name_node.end_byte].decode("utf-8", errors="ignore").strip()
    for child in node.children:
        if child.type in {"identifier", "property_identifier", "type_identifier", "field_identifier", "declarator"}:
            txt = source_bytes[child.start_byte:child.end_byte].decode("utf-8", errors="ignore").strip()
            if txt:
                return txt.split("(")[0].strip()[:64]
    first_line = source_bytes[node.start_byte:min(node.end_byte, node.start_byte + 120)].decode("utf-8", errors="ignore").splitlines()[0]
    return first_line.strip()[:64] or node.type


def extract_semantic_blocks(path: str, content: str, language: str = "") -> list[dict[str, Any]]:
    """Extract top-level & class-member semantic blocks with exact 1-based original line ranges."""
    if not content:
        return []
    lines = content.splitlines()
    lang = EXTENSIONS.get(PurePosixPath(path).suffix.lower(), normalize_language(language))
    blocks: list[dict[str, Any]] = []

    if lang in LANGUAGES:
        try:
            tree = _parse(content, lang)
            src_bytes = content.encode("utf-8")
            method_blocks: list[dict[str, Any]] = []
            container_blocks: list[dict[str, Any]] = []

            def visit(node: Any, enclosing: str = "") -> None:
                ntype = node.type
                if ntype in METHOD_NODE_TYPES:
                    sym = _extract_symbol_name(node, src_bytes)
                    full_sym = f"{enclosing}.{sym}" if enclosing else sym
                    s_line = node.start_point.row + 1
                    e_line = node.end_point.row + 1
                    snippet = "\n".join(lines[s_line - 1:e_line])
                    method_blocks.append({
                        "file": path,
                        "symbol": full_sym,
                        "kind": ntype,
                        "start_line": s_line,
                        "end_line": e_line,
                        "chars": len(snippet),
                        "content": snippet,
                    })
                    return
                if ntype in (BLOCK_NODE_TYPES.get(lang) or set()):
                    sym = _extract_symbol_name(node, src_bytes)
                    full_sym = f"{enclosing}.{sym}" if enclosing else sym
                    s_line = node.start_point.row + 1
                    e_line = node.end_point.row + 1
                    before_count = len(method_blocks)
                    for child in node.children:
                        visit(child, full_sym)
                    if len(method_blocks) == before_count:
                        # Leaf declaration/class without nested methods -> keep as a block itself
                        snippet = "\n".join(lines[s_line - 1:e_line])
                        container_blocks.append({
                            "file": path,
                            "symbol": full_sym,
                            "kind": ntype,
                            "start_line": s_line,
                            "end_line": e_line,
                            "chars": len(snippet),
                            "content": snippet,
                        })
                    return
                for child in node.children:
                    visit(child, enclosing)

            visit(tree.root_node)
            blocks = sorted(method_blocks + container_blocks, key=lambda b: (b["start_line"], b["end_line"]))
        except Exception:
            blocks = []

    # Structural fallback (non-AST or parse-failed files): split into overlapping semantic windows covering head, mid, and tail
    if not blocks and lines:
        chunk_lines = 60
        for idx in range(0, len(lines), chunk_lines):
            s_line = idx + 1
            e_line = min(len(lines), idx + chunk_lines)
            snippet = "\n".join(lines[idx:e_line])
            blocks.append({
                "file": path,
                "symbol": f"lines_{s_line}_{e_line}",
                "kind": "line_window",
                "start_line": s_line,
                "end_line": e_line,
                "chars": len(snippet),
                "content": snippet,
            })
    return blocks


def _collect_rubric_terms(rubric_json: dict[str, Any] | None) -> set[str]:
    terms: set[str] = set()
    if not isinstance(rubric_json, dict):
        return terms
    for dim in rubric_json.get("dimensions") or []:
        if not isinstance(dim, dict):
            continue
        blob = " ".join(
            str(dim.get(k) or "")
            for k in ("name", "criteria", "description", "point_name")
        )
        for sub in dim.get("items") or []:
            if isinstance(sub, dict):
                blob += " " + str(sub.get("name") or "") + " " + str(sub.get("criteria") or "")
        for tok in TOKEN_RE.findall(blob):
            low = tok.lower()
            terms.add(low)
            for zh_key, hints in CONCEPT_HINTS.items():
                if zh_key in low:
                    terms.update(hints)
    return terms


def _collect_evidence_lines(evidence: dict[str, Any] | None) -> dict[str, set[int]]:
    by_file: dict[str, set[int]] = {}
    if not isinstance(evidence, dict):
        return by_file
    for item in evidence.get("files") or []:
        if not isinstance(item, dict):
            continue
        path = str(item.get("file") or "")
        lines = by_file.setdefault(path, set())
        for fact in item.get("facts") or []:
            if isinstance(fact, dict) and isinstance(fact.get("line"), int):
                lines.add(int(fact["line"]))
    return by_file


def _collect_dependency_files(code_json: dict[str, Any]) -> set[str]:
    dep = code_json.get("dependency_graph")
    if not isinstance(dep, dict):
        return set()
    linked: set[str] = set()
    for edge in dep.get("edges") or []:
        if isinstance(edge, dict):
            for k in ("from", "to", "source", "target"):
                val = str(edge.get(k) or "").strip()
                if val:
                    linked.add(val)
    return linked


def _is_entry_or_core_path(path: str) -> bool:
    low = path.lower()
    name = low.rsplit("/", 1)[-1]
    if name in {"main.java", "application.java", "main.py", "app.py", "index.js", "index.ts", "server.js", "main.c", "main.cpp"}:
        return True
    return any(marker in low for marker in ("controller", "service", "engine", "manager", "processor", "handler", "repository", "mapper", "core"))


def _extract_file_header(content: str, first_block_line: int, max_header_lines: int = 25) -> tuple[str, int]:
    lines = content.splitlines()
    cutoff = min(max_header_lines, max(1, first_block_line - 1))
    header_lines = lines[:cutoff]
    # Keep package/import/class declaration lines cleanly
    trimmed = "\n".join(header_lines).strip()
    return trimmed, len(header_lines)


def _format_annotated_blocks(header: str, header_lines: int, selected_blocks: list[dict[str, Any]], omitted_blocks: list[dict[str, Any]]) -> str:
    parts: list[str] = []
    if header:
        parts.append(f"// [L1-L{header_lines} 文件头/类声明与导入]\n{header}")
    for blk in sorted(selected_blocks, key=lambda b: b["start_line"]):
        parts.append(f"// [L{blk['start_line']}-L{blk['end_line']} {blk['kind']} {blk['symbol']}]\n{blk['content']}")
    if omitted_blocks:
        omitted_desc = ", ".join(f"{b['symbol']}(L{b['start_line']}-L{b['end_line']})" for b in omitted_blocks[:12])
        if len(omitted_blocks) > 12:
            omitted_desc += f" 等共 {len(omitted_blocks)} 个块"
        parts.append(f"// [未截断丢弃但因单次预算未展开的符号: {omitted_desc} — 严禁将未展开代码直接判为未实现]")
    return "\n\n".join(parts)


def select_semantic_source_for_prompt(
    code_json: dict[str, Any],
    rubric_json: dict[str, Any] | None = None,
    evidence: dict[str, Any] | None = None,
    *,
    char_budget: int = DEFAULT_SEMANTIC_BUDGET_CHARS,
) -> dict[str, Any]:
    """Build AST-guided full-semantic code view + explicit coverage diagnostics for LLM prompts.

    - Within `char_budget`: sends 100% of in-scope files untruncated (`mode="full"`).
    - Above `char_budget`: selects highest-value complete AST semantic blocks (classes/methods/functions)
      across ALL lines (including after line 100 and EOF!) with original line markers and explicit
      `code_coverage` diagnostics (`mode="semantic_blocks"`).
    """
    prompt_json = deepcopy(code_json)
    files = [item for item in prompt_json.get("file_tree", []) if isinstance(item, dict)]
    scope = prompt_json.get("scoring_scope") if isinstance(prompt_json.get("scoring_scope"), dict) else {}
    scope_files = scope.get("files") if isinstance(scope.get("files"), list) else []
    excluded_count = sum(1 for f in scope_files if isinstance(f, dict) and f.get("role") == "excluded")
    context_count = sum(1 for f in scope_files if isinstance(f, dict) and f.get("role") == "context")

    total_chars = sum(len(item.get("content", "")) for item in files if isinstance(item.get("content"), str))
    all_blocks_by_file: dict[str, list[dict[str, Any]]] = {}
    total_symbols = 0
    for item in files:
        path = str(item.get("path") or "")
        content = item.get("content") if isinstance(item.get("content"), str) else ""
        lang = str(item.get("language") or prompt_json.get("language") or "")
        blks = extract_semantic_blocks(path, content, lang)
        all_blocks_by_file[path] = blks
        total_symbols += len(blks)

    # Tier 1: Everything fits cleanly within semantic budget -> 100% full untruncated source!
    if total_chars <= char_budget:
        for item in files:
            item["prompt_selected"] = "full"
            item["content_truncated"] = False
            if isinstance(item.get("content"), str):
                item["original_chars"] = len(item["content"])
                item["sent_chars"] = len(item["content"])
                item["omitted_lines"] = 0
        coverage = {
            "mode": "full",
            "strategy": "ast_semantic_full",
            "in_scope_files": len(files),
            "excluded_files": excluded_count,
            "context_files": context_count,
            "full_files": len(files),
            "partial_files": 0,
            "original_code_chars": total_chars,
            "sent_code_chars": total_chars,
            "char_coverage_ratio": 1.0,
            "total_ast_symbols": total_symbols,
            "sent_ast_symbols": total_symbols,
            "symbol_coverage_ratio": 1.0,
            "omitted_symbols": [],
            "coverage_incomplete": False,
            "adaptive_batch_recommended": False,
            "char_budget": char_budget,
        }
        prompt_json["file_tree"] = files
        prompt_json["code_coverage"] = coverage
        prompt_json["prompt_truncation"] = {
            "mode": "full",
            "original_code_chars": total_chars,
            "sent_code_chars": total_chars,
            "char_budget": char_budget,
            "reason": f"有效评分源码总计 {total_chars} 字符（<= {char_budget} 语义预算），已 100% 全量送入模型。",
        }
        return prompt_json

    # Tier 2: Exceeds single-request budget -> AST-guided semantic block selection across ENTIRE files (incl. > line 100 & EOF!)
    rubric_terms = _collect_rubric_terms(rubric_json)
    evidence_lines = _collect_evidence_lines(evidence)
    dep_files = _collect_dependency_files(prompt_json)

    # First reserve lightweight headers per file so package/imports/class framing is visible
    headers_by_file: dict[str, tuple[str, int]] = {}
    used_chars = 0
    for item in files:
        path = str(item.get("path") or "")
        content = item.get("content") if isinstance(item.get("content"), str) else ""
        blks = all_blocks_by_file.get(path) or []
        first_line = blks[0]["start_line"] if blks else 1
        hdr, hdr_lines = _extract_file_header(content, first_line, max_header_lines=18)
        headers_by_file[path] = (hdr, hdr_lines)
        used_chars += len(hdr) + 40

    # Score every semantic block globally across all files
    scored_blocks: list[tuple[float, str, int, dict[str, Any]]] = []
    for item in files:
        path = str(item.get("path") or "")
        ev_lines = evidence_lines.get(path) or set()
        in_dep = path in dep_files
        is_core = _is_entry_or_core_path(path)
        blks = all_blocks_by_file.get(path) or []
        for idx, blk in enumerate(blks):
            score = 10.0
            if is_core:
                score += 20.0
            if in_dep:
                score += 15.0
            sym_low = blk["symbol"].lower()
            content_low = blk["content"].lower()
            if "main" in sym_low or blk["kind"] in ("method_declaration", "function_definition", "function_declaration"):
                score += 12.0
            # Rubric semantic relevance: strongly prioritize blocks DEFINING rubric-matched symbols
            # over repetitive caller wrappers that merely reference those names in their body.
            sym_hits = sum(1 for term in rubric_terms if len(term) >= 3 and term in sym_low)
            body_hits = sum(1 for term in rubric_terms if term in content_low and term not in sym_low)
            score += min(70.0, sym_hits * 28.0) + min(24.0, body_hits * 4.0)
            # AST evidence overlap
            ev_hits = sum(1 for ln in ev_lines if blk["start_line"] <= ln <= blk["end_line"])
            score += min(25.0, ev_hits * 4.0)
            # Ensure tail/late-file implementations (> line 100) are NEVER penalized vs head boilerplate
            if blk["start_line"] > 100 and blk["kind"] in METHOD_NODE_TYPES:
                score += 8.0
            # Penalize tiny trivial getters/setters slightly when budget is tight
            if blk["chars"] < 100 and any(sym_low.endswith(p) or f".{p}" in sym_low for p in ("tostring", "hashcode", "equals")):
                score -= 10.0
            scored_blocks.append((-score, path, idx, blk))

    scored_blocks.sort(key=lambda t: (t[0], t[1], t[2]))

    selected_by_file: dict[str, list[dict[str, Any]]] = {str(item.get("path") or ""): [] for item in files}
    omitted_by_file: dict[str, list[dict[str, Any]]] = {str(item.get("path") or ""): [] for item in files}

    for _neg_score, path, _idx, blk in scored_blocks:
        block_cost = blk["chars"] + 64
        if used_chars + block_cost <= char_budget:
            selected_by_file[path].append(blk)
            used_chars += block_cost
        else:
            omitted_by_file[path].append(blk)

    new_file_tree: list[dict[str, Any]] = []
    sent_code_chars = 0
    full_files = 0
    partial_files = 0
    sent_symbols = 0
    omitted_symbols_list: list[dict[str, Any]] = []

    for item in files:
        copied = deepcopy(item)
        path = str(copied.get("path") or "")
        orig_content = copied.get("content") if isinstance(copied.get("content"), str) else ""
        orig_len = len(orig_content)
        sel = selected_by_file.get(path) or []
        omi = omitted_by_file.get(path) or []
        sent_symbols += len(sel)

        if not omi:
            # All blocks in this file fit -> send full untouched content!
            copied["prompt_selected"] = "full"
            copied["content_truncated"] = False
            copied["original_chars"] = orig_len
            copied["sent_chars"] = orig_len
            copied["omitted_lines"] = 0
            sent_code_chars += orig_len
            full_files += 1
        else:
            hdr, hdr_lines = headers_by_file.get(path, ("", 0))
            assembled = _format_annotated_blocks(hdr, hdr_lines, sel, omi)
            copied["content"] = assembled
            copied["prompt_selected"] = "semantic_blocks"
            copied["content_truncated"] = True
            copied["original_chars"] = orig_len
            copied["sent_chars"] = len(assembled)
            kept_line_count = sum(b["end_line"] - b["start_line"] + 1 for b in sel) + hdr_lines
            total_lines = len(orig_content.splitlines())
            copied["omitted_lines"] = max(0, total_lines - kept_line_count)
            copied["selected_symbols"] = [
                {"symbol": b["symbol"], "kind": b["kind"], "start_line": b["start_line"], "end_line": b["end_line"]}
                for b in sorted(sel, key=lambda x: x["start_line"])
            ]
            copied["omitted_symbols"] = [
                {"symbol": b["symbol"], "kind": b["kind"], "start_line": b["start_line"], "end_line": b["end_line"], "chars": b["chars"]}
                for b in sorted(omi, key=lambda x: x["start_line"])
            ]
            sent_code_chars += len(assembled)
            partial_files += 1
            for b in sorted(omi, key=lambda x: x["start_line"]):
                omitted_symbols_list.append({
                    "file": path,
                    "symbol": b["symbol"],
                    "kind": b["kind"],
                    "start_line": b["start_line"],
                    "end_line": b["end_line"],
                    "chars": b["chars"],
                })
        new_file_tree.append(copied)

    char_ratio = round(min(1.0, sent_code_chars / max(1, total_chars)), 4)
    sym_ratio = round(min(1.0, sent_symbols / max(1, total_symbols)), 4)
    coverage_incomplete = len(omitted_symbols_list) > 0
    coverage = {
        "mode": "semantic_blocks",
        "strategy": "ast_semantic_blocks",
        "in_scope_files": len(files),
        "excluded_files": excluded_count,
        "context_files": context_count,
        "full_files": full_files,
        "partial_files": partial_files,
        "original_code_chars": total_chars,
        "sent_code_chars": sent_code_chars,
        "char_coverage_ratio": char_ratio,
        "total_ast_symbols": total_symbols,
        "sent_ast_symbols": sent_symbols,
        "symbol_coverage_ratio": sym_ratio,
        "omitted_symbols": omitted_symbols_list[:40],
        "omitted_symbols_total": len(omitted_symbols_list),
        "coverage_incomplete": coverage_incomplete,
        "adaptive_batch_recommended": coverage_incomplete,
        "char_budget": char_budget,
    }
    prompt_json["file_tree"] = new_file_tree
    prompt_json["code_coverage"] = coverage
    prompt_json["prompt_truncation"] = {
        "mode": "semantic_blocks",
        "original_code_chars": total_chars,
        "sent_code_chars": sent_code_chars,
        "char_budget": char_budget,
        "full_files": full_files,
        "partial_files": partial_files,
        "omitted_symbols_total": len(omitted_symbols_list),
        "file_strategy": "按 AST 类/方法/函数语义块与 Rubric/依赖关联优先保留完整实现（含第100行之后与文件末尾代码），并附精确原始行号与覆盖率诊断。",
    }
    return prompt_json
