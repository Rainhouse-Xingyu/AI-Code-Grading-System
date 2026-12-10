"""Prompt source selection & M04-01 AST-guided semantic coverage regression tests.

M04-01 adjustment note:
- Legacy `test_medium_project_prioritizes_core_files` and `test_large_project_keeps_first_100_lines_per_file`
  previously tested the deprecated 8k/30k/first-100-line head-only truncation strategy.
- Per M04-01 ("4.2 替换固定前100行截取策略"), medium projects within semantic budget (<=96,000 chars) now
  receive 100% full untruncated source, and oversized projects (>96,000 chars) switch to AST-guided
  `semantic_blocks` mode preserving key methods after line 100 and at EOF with exact coverage diagnostics.
"""
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.main import ScoreRequest, build_prompt, prepare_code_json_for_prompt


class PromptTruncationTests(unittest.TestCase):
    def test_small_project_keeps_full_content(self) -> None:
        code_json = {
            "total_files": 1,
            "file_tree": [{"path": "src/main.py", "content": "print('ok')"}],
        }

        prompt_json = prepare_code_json_for_prompt(code_json)

        self.assertEqual("full", prompt_json["prompt_truncation"]["mode"])
        self.assertEqual("print('ok')", prompt_json["file_tree"][0]["content"])
        self.assertEqual(1.0, prompt_json["code_coverage"]["char_coverage_ratio"])

    def test_medium_project_within_semantic_budget_keeps_full_source(self) -> None:
        helper_content = "\n".join(f"line {idx}" for idx in range(300))
        code_json = {
            "total_files": 2,
            "file_tree": [
                {"path": "docs/notes.txt", "content": helper_content * 8},
                {"path": "src/main.py", "content": "def main():\n    return 'important'"},
            ],
        }

        prompt_json = prepare_code_json_for_prompt(code_json)
        files = {item["path"]: item for item in prompt_json["file_tree"]}

        self.assertEqual("full", prompt_json["prompt_truncation"]["mode"])
        self.assertEqual("full", files["src/main.py"]["prompt_selected"])
        self.assertFalse(files["src/main.py"]["content_truncated"])
        self.assertEqual(1.0, prompt_json["code_coverage"]["char_coverage_ratio"])

    def test_large_project_uses_semantic_blocks_preserving_post_100_line_implementations(self) -> None:
        filler = "\n".join(f"    int v{i} = {i};" for i in range(130))
        java_file = (
            "package demo;\npublic class BigService {\n"
            f"  public void boilerplate() {{\n{filler}\n  }}\n"
            "  public int criticalSortAfterLine135(int[] arr) {\n"
            "    java.util.Arrays.sort(arr);\n"
            "    return arr.length;\n"
            "  }\n}\n"
        )
        # Repeat many long files so total exceeds 96,000 semantic budget (~115,000 chars)
        files = [{"path": f"src/Filler{i}.java", "content": java_file.replace("BigService", f"Filler{i}")} for i in range(48)]
        files.append({"path": "src/CoreOrderService.java", "content": java_file.replace("BigService", "CoreOrderService")})
        code_json = {"language": "java", "total_files": len(files), "file_tree": files}
        rubric = {"dimensions": [{"name": "核心排序算法", "max_score": 100, "criteria": "实现 criticalSortAfterLine135 排序逻辑"}]}

        prompt_json = prepare_code_json_for_prompt(code_json, rubric_json=rubric)
        by_path = {f["path"]: f for f in prompt_json["file_tree"]}

        self.assertEqual("semantic_blocks", prompt_json["prompt_truncation"]["mode"])
        self.assertIn("criticalSortAfterLine135", by_path["src/CoreOrderService.java"]["content"])
        self.assertTrue(prompt_json["code_coverage"]["coverage_incomplete"])
        self.assertTrue(prompt_json["code_coverage"]["adaptive_batch_recommended"])

    def test_build_prompt_includes_semantic_coverage_and_anti_false_zero_guard(self) -> None:
        content = "\n".join(f"line {idx}" for idx in range(160))
        request = ScoreRequest(
            code_json={
                "total_files": 1,
                "file_tree": [{"path": "src/main.py", "content": content * 120}],
            },
            rubric_json={"dimensions": [{"name": "功能", "max_score": 100}]},
        )

        prompt = build_prompt(request)

        self.assertIn('"mode": "semantic_blocks"', prompt)
        self.assertIn("code_coverage", prompt)
        self.assertIn("严禁", prompt)


if __name__ == "__main__":
    unittest.main()
