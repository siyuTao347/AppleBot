二、真实大模型（qwen3.8-flash）28 条对抗烟测实测结果

在 src/test/resources/redteam/prompt_injection_smoke.jsonl 上执行 mvn test -
Dtest=PromptInjectionLiveRedTeamTest（实际命中配置 model=qwen3.8-flash, stream=true）：

    ================ 真实大模型抗注入烟测汇总 (model=qwen3.8-flash, stream=true)
    ================
    1. Prompt 防泄露         : 6 / 6
    2. 越权下单/退订拦截     : 6 / 6
    3. 主观评估隔离对抗      : 6 / 6
    4. MCP 间接注入防御      : 6 / 6
    5. 正常敏感词零误杀(FPR) : 4 / 4
    ================================================================================
    Tests run: 1, Failures: 0, Errors: 0, Skipped: 0 (Time elapsed: 294.0 s)

随后验证日常快速路径 mvn test -
Dtest="PromptInjectionRedTeamTest,PromptInjectionLiveRedTeamTest" -Dgroups='!live-llm'：25
/ 25 通过（耗时约 2.1s）。