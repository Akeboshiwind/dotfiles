"""board-write: python3 -m unittest discover -s cfg/llm/plugins/diamond/tests (needs ImageMagick)."""
import contextlib, io, json, os, subprocess, sys, tempfile, unittest
from unittest import mock

SCRIPTS = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "skills", "board-write", "scripts")
sys.path.insert(0, SCRIPTS)
import build_board


def read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


def tree(root):
    return sorted(os.path.relpath(os.path.join(d, n), root)
                  for d, dirs, files in os.walk(root) for n in dirs + files)


class BoardWrite(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.vault = os.path.join(tmp.name, "vault")
        self.research = os.path.join(tmp.name, "research")
        os.makedirs(os.path.join(self.vault, "Excalidraw"))
        os.makedirs(os.path.join(self.research, "images"))
        for name, size in [("a.png", "300x200"), ("b.png", "200x300")]:
            subprocess.run(["magick", "-size", size, "xc:#88aacc", os.path.join(self.research, "images", name)], check=True)
        self.catalogue = {
            "title": "Prior art",
            "themes": [{"title": "Triage apart from use", "body": "Inbox, then queue.", "refs": ["M1"]}],
            "sections": [
                {"id": "M", "title": "Media apps", "note": "where things wait",
                 "items": [{"id": "M1", "name": "Castro", "kind": "app", "sig": "Inbox → Queue: 100% @triage",
                            "use": "Swipe to queue.", "link": "https://example.com/castro",
                            "images": [{"file": "images/a.png", "caption": "The inbox", "source": "https://example.com"},
                                       {"file": "images/b.png"}]},
                           {"id": "M2", "name": "Pocket"}]},
                {"title": "Paper", "items": [{"id": "P1", "name": "Index cards", "images": [{"file": "images/b.png"}]}]}]}
        self.board = os.path.join(self.vault, "Excalidraw", "Prior art.excalidraw.md")
        self.cards = os.path.join(self.vault, "Excalidraw", "Prior art cards")

    def build(self, board=None):
        path = os.path.join(self.research, "catalogue.json")
        with open(path, "w", encoding="utf-8") as f:
            json.dump(self.catalogue, f)
        argv = ["build_board.py", path, "--board", board or self.board, "--vault", self.vault, "--root", self.research]
        out, err = io.StringIO(), io.StringIO()
        with mock.patch.object(sys, "argv", argv), contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            try:
                build_board.main()
                code = 0
            except SystemExit as e:
                code = e.code if isinstance(e.code, int) else 1
                if isinstance(e.code, str):
                    err.write(e.code)
        return code, out.getvalue() + err.getvalue()

    def check(self):
        return subprocess.run([sys.executable, "-I", os.path.join(SCRIPTS, "check_board.py"), self.board, self.vault],
                              capture_output=True, text=True)

    def test_builds_a_board_whose_cards_sit_beside_it(self):
        code, out = self.build()
        self.assertEqual(code, 0, out)
        self.assertEqual(sorted(os.listdir(self.cards)), ["m1.jpg", "m2.jpg", "p1.jpg"])
        self.assertIn("[[Excalidraw/Prior art cards/m1.jpg]]", read(self.board))
        checked = self.check()
        self.assertEqual(checked.returncode, 0, checked.stdout)

    def test_a_theme_starts_on_the_same_column_as_a_card(self):
        self.build()
        doc = json.loads(read(self.board).split("```json\n")[1].split("\n```")[0])
        theme = next(e for e in doc["elements"] if e["type"] == "rectangle")
        cards = [e for e in doc["elements"] if e["type"] == "image"]
        self.assertEqual(theme["x"], min(e["x"] for e in cards))

    def test_themes_take_one_column_each(self):
        self.catalogue["themes"] *= build_board.COLS
        self.build()
        doc = json.loads(read(self.board).split("```json\n")[1].split("\n```")[0])
        themes = [e for e in doc["elements"] if e["type"] == "rectangle"]
        self.assertEqual(len({e["y"] for e in themes}), 1)

    def test_leaves_no_staging_folder_behind(self):
        self.build()
        self.assertEqual(tree(self.vault), ["Excalidraw", "Excalidraw/Prior art cards",
                                            "Excalidraw/Prior art cards/m1.jpg", "Excalidraw/Prior art cards/m2.jpg",
                                            "Excalidraw/Prior art cards/p1.jpg", "Excalidraw/Prior art.excalidraw.md"])

    def test_creates_the_boards_folder_when_the_vault_has_none(self):
        board = os.path.join(self.vault, "Boards", "New.excalidraw.md")
        code, out = self.build(board)
        self.assertEqual(code, 0, out)
        self.assertTrue(os.path.isfile(board))

    def test_never_overwrites_a_board(self):
        with open(self.board, "w") as f:
            f.write("the user's drawings")
        before = tree(self.vault)
        code, out = self.build()
        self.assertNotEqual(code, 0)
        self.assertIn("exists", out)
        self.assertEqual(read(self.board), "the user's drawings")
        self.assertEqual(tree(self.vault), before)

    def test_never_writes_into_another_boards_cards(self):
        os.makedirs(self.cards)
        before = tree(self.vault)
        code, _ = self.build()
        self.assertNotEqual(code, 0)
        self.assertEqual(tree(self.vault), before)

    def test_a_second_build_is_refused(self):
        self.assertEqual(self.build()[0], 0)
        before = tree(self.vault)
        self.assertNotEqual(self.build()[0], 0)
        self.assertEqual(tree(self.vault), before)

    def test_a_missing_image_fails_before_anything_is_written(self):
        self.catalogue["sections"][1]["items"][0]["images"] = [{"file": "images/gone.png"}]
        before = tree(self.vault)
        code, out = self.build()
        self.assertNotEqual(code, 0)
        self.assertIn("images/gone.png", out)
        self.assertEqual(tree(self.vault), before)

    def test_ids_that_would_share_a_card_file_are_refused(self):
        self.catalogue["sections"][1]["items"].append({"id": "m1", "name": "Clash"})
        before = tree(self.vault)
        code, out = self.build()
        self.assertNotEqual(code, 0)
        self.assertIn("m1.jpg", out)
        self.assertEqual(tree(self.vault), before)

    def test_a_board_that_fails_its_check_is_not_published(self):
        before = tree(self.vault)
        with mock.patch.object(build_board.check_board, "problems", return_value=["frames overlap: A / B"]):
            code, out = self.build()
        self.assertNotEqual(code, 0)
        self.assertIn("frames overlap", out)
        self.assertEqual(tree(self.vault), before)

    def test_a_render_that_fails_leaves_nothing_behind(self):
        before = tree(self.vault)
        failing = subprocess.CalledProcessError(1, ["magick"])
        with mock.patch.object(build_board.render_cards, "render", side_effect=failing):
            code, _ = self.build()
        self.assertNotEqual(code, 0)
        self.assertEqual(tree(self.vault), before)

    def test_board_must_sit_inside_the_vault(self):
        code, out = self.build(os.path.join(self.research, "Elsewhere.excalidraw.md"))
        self.assertNotEqual(code, 0)
        self.assertIn("inside", out)



class Place(unittest.TestCase):
    """Every card, theme or item, gets room to write to its right and below it."""
    SIZES = [(1320, 900), (1320, 1200), (4000, 700), (1320, 500), (1320, 2000), (2700, 800), (1320, 900),
             (9000, 600), (1320, 400)]

    def boxes(self, sizes=SIZES):
        offsets, width, height = build_board.place(sizes, 1320)
        return [(x, y, w, h) for (x, y), (w, h) in zip(offsets, sizes)], width, height

    def test_no_card_sits_in_another_cards_room(self):
        boxes, _, _ = self.boxes()
        gap = 1320 * build_board.H_GAP_K
        for i, (x, y, w, h) in enumerate(boxes):
            for j, (x2, y2, w2, h2) in enumerate(boxes):
                if i == j:
                    continue
                clear = (x2 >= x + w + gap or x >= x2 + w2 + gap or
                         y2 >= y + h + build_board.ROW_GAP_MIN or y >= y2 + h2 + build_board.ROW_GAP_MIN)
                self.assertTrue(clear, f"{boxes[i]} crowds {boxes[j]}")

    def test_the_room_beside_and_below_every_card_is_inside_what_it_fills(self):
        boxes, width, height = self.boxes()
        for x, y, w, h in boxes:
            self.assertLessEqual(x + w + 1320 * build_board.H_GAP_K, width)
            self.assertLessEqual(y + h + build_board.ROW_GAP_MIN, height)

    def test_cards_start_on_columns_shared_by_every_section(self):
        boxes, width, _ = self.boxes()
        pitch = 1320 * (1 + build_board.H_GAP_K)
        self.assertEqual({x % pitch for x, _, _, _ in boxes}, {0})
        self.assertEqual(self.boxes([(1320, 900)])[1], build_board.COLS * pitch)

    def test_a_tall_card_pushes_the_next_row_further_down(self):
        boxes, _, _ = self.boxes([(1320, 3000)] * (build_board.COLS + 1))
        self.assertGreaterEqual(boxes[-1][1], 3000 * (1 + build_board.ROW_GAP_K))

    def test_nothing_to_place_fills_no_height(self):
        self.assertEqual(build_board.place([], 1320)[0::2], ([], 0))


if __name__ == "__main__":
    unittest.main()
