package com.mei.zhgy.service.agent;

import com.mei.zhgy.service.copilot.AgriculturalAgentHarness;
import com.mei.zhgy.service.copilot.CopilotStableContext;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AgronomyMainlineATest {

    private final AgronomyCriticService critic = new AgronomyCriticService();

    @Test
    void criticDetectsTankMixIncompatibilityWhenIntervalMissing() {
        AgronomyCriticService.CriticResult res = critic.auditAnswer(
                "石硫合剂和吡唑醚菌酯能不能混用？",
                "建议本周直接将石硫合剂与吡唑醚菌酯一起喷雾防治褐腐病。",
                "脆李"
        );
        assertFalse(res.passed(), "Expected tank-mix violation");
        assertEquals("HIGH", res.severity());
        assertTrue(res.guardrailNotice().contains("农艺合规自检提醒"));
        assertTrue(res.guardrailNotice().contains("混"));
    }

    @Test
    void criticPassesTankMixWhenExplicitlyWarned() {
        AgronomyCriticService.CriticResult res = critic.auditAnswer(
                "石硫合剂和吡唑醚菌酯能不能混用？",
                "石硫合剂为强碱性药剂，严禁与吡唑醚菌酯混用，两者喷施至少需间隔 10-15 天以上。",
                "脆李"
        );
        assertTrue(res.passed(), "Expected clean pass when warning already present");
        assertEquals("", res.guardrailNotice());
    }

    @Test
    void criticDetectsBloomBeeToxicity() {
        AgronomyCriticService.CriticResult res = critic.auditAnswer(
                "盛花期有蚜虫怎么打药？",
                "盛花期可直接喷施吡虫啉和高效氯氟氰菊酯快速杀蚜。",
                "脆李"
        );
        assertFalse(res.passed());
        assertEquals("HIGH", res.severity());
        assertTrue(res.guardrailNotice().contains("花期"));
    }

    @Test
    void criticDetectsHarvestPhiMissing() {
        AgronomyCriticService.CriticResult res = critic.auditAnswer(
                "采收期果面有褐腐病怎么处理？",
                "采收期建议立即喷施吡唑醚菌酯 1500 倍液防治。",
                "脆李"
        );
        assertFalse(res.passed());
        assertTrue(res.guardrailNotice().contains("安全间隔期") || res.guardrailNotice().contains("采"));
    }

    @Test
    void criticDetectsCrossCropContamination() {
        AgronomyCriticService.CriticResult res = critic.auditAnswer(
                "巫山脆李采后期怎么施肥？",
                "春见橘橙（耙耙柑）采后管理应重点针对柑橘溃疡病和脐橙裂果进行水肥调控，柑橘园需注意保果。",
                "脆李"
        );
        assertFalse(res.passed());
        assertTrue(res.guardrailNotice().contains("脆李"));
    }

    @Test
    void harnessInjectsLivePolicySummaryIntoEnvironmentJson() {
        AgriculturalAgentHarness harness = new AgriculturalAgentHarness();
        CopilotStableContext scope = new CopilotStableContext();
        scope.setFarmId("7");
        scope.setFieldId("L-01");
        Map<String, Object> policy = Map.of(
                "todaySprayWindow", "OPTIMAL",
                "sprayWindowReason", "风力平稳，无降水",
                "promptSummary", "当前 8 条农情规则生效，今日打药窗口适宜",
                "triggeredCount", 2
        );
        String envJson = harness.environment(
                "2026-11-30", scope, "脆李", "落叶期",
                Map.of(), List.of(), "今天适不适合打药？",
                true, false, false, policy
        );
        assertTrue(envJson.contains("\"policySummary\""));
        assertTrue(envJson.contains("OPTIMAL"));
        assertTrue(AgriculturalAgentHarness.SYSTEM_PROMPT.contains("query_agronomy_ontology"));
        assertTrue(AgriculturalAgentHarness.SYSTEM_PROMPT.contains("evaluate_agronomy_policy"));
    }
}
