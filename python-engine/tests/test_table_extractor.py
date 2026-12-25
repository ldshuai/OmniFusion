import unittest
from unittest.mock import AsyncMock, patch

from app.spider.interpreter import SpiderInterpreter, extract_values


class TableExtractorTest(unittest.IsolatedAsyncioTestCase):
    def test_grid_preserves_alignment_and_links(self):
        html = """
        <table class="data"><tr><th colspan="4">Header</th></tr>
        <tr><th><a href="/first">First</a><sup>[1]</sup></th>
        <td rowspan="2">Shared</td><td>May 1944<br>Dec 1952</td><td></td></tr>
        <tr><th>Second</th><td colspan="2">Later</td></tr></table>"""
        tables = {}

        def column(expr):
            return extract_values(html, "TABLE", "table.data | " + expr, True,
                                  tables=tables, base_url="https://example.org/page")

        self.assertEqual(["1. Header (First)", "2. Header (Shared)", "3. Header (May 1944 ; Dec 1952)",
                          "4. Header ()"], column("headers"))
        self.assertEqual(["First", "Second"], column("1"))
        self.assertEqual(["First", None], column("1 | label"))
        self.assertEqual(["https://example.org/first", None], column("1 | href"))
        self.assertEqual(["Shared", "Shared"], column("2"))
        self.assertEqual(["May 1944 ; Dec 1952", "Later"], column("3 | text"))
        self.assertEqual(["", "Later"], column("4"))
        with self.assertRaises(ValueError):
            column("5")
        with self.assertRaises(ValueError):
            column("0")

    async def test_get_retries_transient_disconnect_but_respects_explicit_zero(self):
        import httpx
        from app.spider.interpreter import FlowContext
        url = "https://example.org/table"
        engine = SpiderInterpreter("http://core", "", "", "", "")
        with patch("httpx.AsyncClient.request", new_callable=AsyncMock) as request:
            request.side_effect = [httpx.ConnectError(""), httpx.Response(200, request=httpx.Request("GET", url))]
            await engine._exec_crawl({"url": url}, FlowContext())
            self.assertEqual(request.await_count, 2)
            for options in [{"retries": 0}, {"method": "POST"}]:
                request.reset_mock()
                request.side_effect = httpx.ConnectError("")
                with self.assertRaisesRegex(RuntimeError, "ConnectError"):
                    await engine._exec_crawl({"url": url, "dedupUrl": False, **options}, FlowContext())
                self.assertEqual(request.await_count, 1)

    async def test_sql_rows_are_encoded_as_data(self):
        import json
        engine = SpiderInterpreter("http://core", "", "", "", "")
        engine.extracted_outputs = [{"name": "船厂 O'Neil {{variable}}"}]
        params = {"datasourceId": 1, "sql": "SELECT '{{rowsJsonHex}}'"}
        with patch("httpx.AsyncClient.post", new_callable=AsyncMock) as post:
            await engine._exec_sql(params, {}, True)
            post.assert_not_called()
            post.return_value.status_code = 200
            post.return_value.json = lambda: {"data": {"type": "UPDATE", "affectedRows": 1}}
            await engine._exec_sql(params, {}, False)
            encoded = post.call_args.kwargs["json"]["sql"].split("'")[1]
            self.assertEqual(engine.extracted_outputs, json.loads(bytes.fromhex(encoded)))


if __name__ == "__main__":
    unittest.main()
