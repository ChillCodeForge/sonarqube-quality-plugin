# Reports the tools wrote

Each file is the unchanged report of one tool, run on 2026-12-22 over the same
small `clamp` function and one test that leaves survivors. `ToolReportsTest`
holds the plugin's score to the one the tool printed.

| file | tool | printed score |
|---|---|---|
| `stryker-net.json.gz` | Stryker.NET 5.2.0 | 55.56 % |
| `mull.json.gz` | Mull 0.39.2, LLVM 21 | 76 % (rounded down) |
| `infection.json.gz` | Infection 0.35.16 | 66.67 % MSI |
| `gremlins.json.gz` | gremlins 0.10.0 | 50 % test efficacy, 80 % mutator coverage |
| `cosmic-ray.jsonl.gz` | cosmic-ray 8.9.0 | 25 % survival rate |
| `mutation-test.xml.gz` | mutation-test 1.8.1, with shell rules | 44.44 % not detected |
