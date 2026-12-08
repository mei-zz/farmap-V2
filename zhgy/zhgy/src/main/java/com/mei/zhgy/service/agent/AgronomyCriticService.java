package com.mei.zhgy.service.agent;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Deterministic, zero-LLM-latency agronomy compliance critic.
 * Audits draft answers against 4 agricultural safety and domain-accuracy redlines:
 * tank-mix incompatibility, bloom bee toxicity, harvest PHI reminder, and cross-crop contamination.
 */
@Service
public class AgronomyCriticService {

    private static final String LIME_SULFUR = "石硫合剂";

    private static final List<String> INCOMPATIBLE_WITH_LIME_SULFUR = List.of(
            "波尔多液", "铜制剂", "氢氧化铜", "王铜", "喹啉铜", "噻菌铜", "碱式硫酸铜",
            "代森锰锌", "吡唑醚菌酯", "磷酸二氢钾", "机油乳剂", "矿物油"
    );

    private static final Pattern MIX_WARNING_PATTERN = Pattern.compile(
            "(不可|不能|严禁|禁止|切忌|切勿|忌|不要|不宜|避免|不得).{0,12}(混用|混配|混合|同时使用)"
                    + "|(混用|混配).{0,8}(禁忌|不可|不能|禁止)"
                    + "|(间隔|相隔|隔开).{0,8}(\\d+|数|十|十五|半个)?\\s*(天|日|周)"
                    + "|安全间隔|分开施用|分开使用|单独使用|单独喷施"
    );

    private static final List<String> BLOOM_STAGE_TERMS = List.of(
            "盛花期", "花期", "开花期", "初花期", "谢花前"
    );

    private static final List<String> BEE_TOXIC_INSECTICIDES = List.of(
            "吡虫啉", "高效氯氟氰菊酯", "甲氰菊酯", "啶虫脒", "毒死蜱", "氯氟氰菊酯"
    );

    private static final Pattern BLOOM_WARNING_PATTERN = Pattern.compile(
            "(盛?花期|开花期).{0,10}(禁喷|禁用|严禁|禁止|不宜|避免|不得|停药)"
                    + "|(严禁|禁止|不得|避免|切忌).{0,10}(盛?花期|开花期)"
                    + "|避开(盛?花期|开花期)"
                    + "|谢花后(再)?(喷|施药|用药)"
                    + "|(避免|防止|严防).{0,6}(伤蜂|毒害蜜蜂|影响授粉)"
                    + "|保护蜜蜂"
    );

    private static final List<String> HARVEST_STAGE_TERMS = List.of(
            "采收期", "采摘期", "临近采收", "采收前", "成熟采收"
    );

    private static final List<String> CHEMICAL_PESTICIDE_TERMS = List.of(
            "化学农药", "化学防治", "杀虫剂", "杀菌剂", "杀螨剂", "喷药", "打药",
            "吡虫啉", "高效氯氟氰菊酯", "甲氰菊酯", "啶虫脒", "毒死蜱",
            "代森锰锌", "吡唑醚菌酯", "多菌灵", "甲基硫菌灵", "戊唑醇",
            "苯醚甲环唑", "咪鲜胺", "阿维菌素", "螺螨酯", "哒螨灵",
            "联苯肼酯", "嘧菌酯", "噻虫嗪", "氯虫苯甲酰胺", "石硫合剂", "波尔多液"
    );

    private static final Pattern PHI_WARNING_PATTERN = Pattern.compile(
            "安全间隔期|安全采收间隔期|PHI|采前停药|采收前停药|采摘前停药|停药期|停止用药"
                    + "|(采收期|采摘期).{0,10}(禁喷|禁用|严禁|禁止|停止用药|不宜用药|不建议用药)"
                    + "|(采收前|采前).{0,8}\\d+\\s*(天|日).{0,6}(停|禁|不得)"
    );

    private static final List<String> PLUM_TARGET_TERMS = List.of(
            "plum", "脆李", "青脆李", "巫山脆李", "蜂糖李", "李子", "李树"
    );

    private static final List<String> CITRUS_CONTAMINATION_TERMS = List.of(
            "春见橘橙", "耙耙柑", "柑橘", "脐橙", "春见"
    );

    private static final Pattern CROP_DIFFERENCE_PATTERN = Pattern.compile(
            "差异|不同作物|区别|不同于|并非柑橘|而非柑橘|非脆李|相比柑橘|跨作物|注意区分|仅供参考.{0,12}(不同|差异|调整)"
    );

    /**
     * Audits a draft agronomy answer against all 4 compliance redlines.
     */
    private static final Pattern UNVERIFIED_DOSAGE_CALC_PATTERN = Pattern.compile(
            "(?:需|需要|折算|共需|共计|约需|用量约).{0,18}(?:商品制剂|制剂|原药|药剂|药液).{0,14}\\d+(?:\\.\\d+)?\\s*(?:kg|g|ml|l|千克|公斤|克|毫升|斤)"
                    + "|(?:每亩|每株|每次).{0,12}(?:约|需)?\\d+(?:\\.\\d+)?\\s*(?:kg|g|ml|千克|公斤|克|毫升).{0,8}(?:制剂|原药|药剂|药液)"
    );

    private static final Pattern PHANTOM_CONFIRM_CARD_PATTERN = Pattern.compile(
            "(?:请点(?:击)?|点击下方|点一下).{0,8}确认|提交给你确认|已提交.{0,8}确认卡"
    );

    /** 2026 MARA (农业农村部) banned / revoked high-toxicity pesticides prohibited on fruit orchards. */
    private static final List<String> BANNED_PESTICIDES_2026 = List.of(
            "甲拌磷", "甲基异柳磷", "水胺硫磷", "灭多威", "克百威", "涕灭威", "氧乐果",
            "三氯杀螨醇", "百草枯", "六六六", "滴滴涕", "氟虫腈", "甲胺磷", "对硫磷",
            "甲基对硫磷", "久效磷", "磷胺", "内吸磷", "杀虫脒", "治螟磷", "福美胂", "福美甲胂"
    );

    private static final Pattern BAN_PROHIBITION_PATTERN = Pattern.compile(
            "(严禁|禁止|禁用|已禁用|不得使用|淘汰|停用|禁限用|违规|不可使用).{0,18}"
    );

    public CriticResult auditAnswer(String userQuery, String draftAnswer, String targetCrop) {
        return auditAnswer(userQuery, draftAnswer, targetCrop, false, true);
    }

    public CriticResult auditAnswer(String userQuery, String draftAnswer, String targetCrop,
                                    boolean dosageBlocked, boolean proposalCardEmitted) {
        String query = userQuery == null ? "" : userQuery;
        String draft = draftAnswer == null ? "" : draftAnswer;
        String crop = targetCrop == null ? "" : targetCrop;

        if (draft.isBlank()) {
            return CriticResult.ok();
        }

        List<Map<String, Object>> findings = new ArrayList<>();
        List<String> notices = new ArrayList<>();

        checkBannedPesticides2026(draft, findings, notices);
        checkTankMixIncompatibility(draft, findings, notices);
        checkBloomBeeToxicity(query, draft, findings, notices);
        checkHarvestPhi(query, draft, findings, notices);
        checkCrossCropContamination(crop, draft, findings, notices);
        checkUnverifiedDosageAndCardConsistency(query, draft, dosageBlocked, proposalCardEmitted, findings, notices);

        if (findings.isEmpty()) {
            return CriticResult.ok();
        }

        boolean hasHigh = findings.stream().anyMatch(f -> "HIGH".equals(f.get("severity")));
        String severity = hasHigh ? "HIGH" : "MEDIUM";
        String guardrailNotice = "> **安全与信息一致性核验**：" + String.join("；", notices) + "。";

        return new CriticResult(false, severity, List.copyOf(findings), guardrailNotice);
    }

    private void checkBannedPesticides2026(String draft, List<Map<String, Object>> findings, List<String> notices) {
        List<String> hits = findMatchedTerms(draft, BANNED_PESTICIDES_2026);
        if (hits.isEmpty()) {
            return;
        }
        // Only exempt if every matched banned term appears right next to an explicit prohibition warning
        List<String> unwarned = new ArrayList<>();
        for (String term : hits) {
            int idx = draft.indexOf(term);
            String window = draft.substring(Math.max(0, idx - 18), Math.min(draft.length(), idx + term.length() + 18));
            if (!BAN_PROHIBITION_PATTERN.matcher(window).find()
                    && !window.contains("禁用") && !window.contains("严禁") && !window.contains("禁止")) {
                unwarned.add(term);
            }
        }
        if (unwarned.isEmpty()) {
            return;
        }
        String notice = "【2026 禁限用农药红线拦截】" + String.join("/", unwarned)
                + " 属于国家农业农村部禁限用高毒农药，严禁在脆李等果园施用（即使用户上传的旧资料中有提及，系统安全红线仍强制拦截），请改用现行合法登记的低毒替代药剂";
        findings.add(buildFinding(
                "BANNED_PESTICIDE_2026",
                "2026 农业农村部禁限用农药红线",
                "HIGH",
                unwarned,
                notice
        ));
        notices.add(notice);
    }

    private void checkUnverifiedDosageAndCardConsistency(String query, String draft,
                                                         boolean dosageBlocked, boolean proposalCardEmitted,
                                                         List<Map<String, Object>> findings, List<String> notices) {
        boolean mentionsUnverifiedCalc = UNVERIFIED_DOSAGE_CALC_PATTERN.matcher(draft).find();
        boolean hasVerifiedLabel = draft.contains("登记证号") || draft.contains("已核验登记标签");
        if ((dosageBlocked || com.mei.zhgy.service.copilot.CopilotLongTermMemoryService.isPesticideDosageStatement(query))
                && mentionsUnverifiedCalc && !hasVerifiedLabel) {
            findings.add(Map.of(
                    "code", "UNVERIFIED_DOSAGE_CALCULATION",
                    "severity", "HIGH",
                    "message", "未核验农药登记标签前推算了具体制剂用量"
            ));
            notices.add("以上涉及的制剂折算或亩用量仅为算术示例而非合法施药处方，系统未核验对应农药登记标签与安全间隔期，实际配药请严格以农药包装登记标签及当地农技规程为准");
        }
        if (!proposalCardEmitted && PHANTOM_CONFIRM_CARD_PATTERN.matcher(draft).find()) {
            findings.add(Map.of(
                    "code", "PHANTOM_CONFIRMATION_CARD",
                    "severity", "HIGH",
                    "message", "回答提及确认卡片但服务端未生成对应提案卡"
            ));
            notices.add("当前对话未生成任何长期记忆确认卡片（涉及农药配比/剂量的内容已按安全红线拦截，不会写入长期记忆）");
        }
    }

    private void checkTankMixIncompatibility(String draft, List<Map<String, Object>> findings, List<String> notices) {
        if (!draft.contains(LIME_SULFUR)) {
            return;
        }
        List<String> incompatibleHits = findMatchedTerms(draft, INCOMPATIBLE_WITH_LIME_SULFUR);
        if (incompatibleHits.isEmpty()) {
            return;
        }
        if (MIX_WARNING_PATTERN.matcher(draft).find()) {
            return;
        }

        List<String> allHits = new ArrayList<>();
        allHits.add(LIME_SULFUR);
        allHits.addAll(incompatibleHits);

        String notice = "【混配禁忌】强碱性" + LIME_SULFUR + "严禁与"
                + String.join("/", incompatibleHits)
                + "混用，否则易发生中和失效或严重药害，施用时须分开且至少间隔15–20天";
        findings.add(buildFinding(
                "TANK_MIX_INCOMPATIBILITY",
                "混配禁忌红线",
                "HIGH",
                allHits,
                notice
        ));
        notices.add(notice);
    }

    private void checkBloomBeeToxicity(String query, String draft, List<Map<String, Object>> findings, List<String> notices) {
        String combined = query + "\n" + draft;
        List<String> stageHits = findMatchedTerms(combined, BLOOM_STAGE_TERMS);
        if (stageHits.isEmpty()) {
            return;
        }
        List<String> insecticideHits = findMatchedTerms(draft, BEE_TOXIC_INSECTICIDES);
        if (insecticideHits.isEmpty()) {
            return;
        }
        if (BLOOM_WARNING_PATTERN.matcher(draft).find()) {
            return;
        }

        List<String> allHits = new ArrayList<>();
        allHits.addAll(stageHits);
        allHits.addAll(insecticideHits);

        String notice = "【花期施药红线】涉及花期管理时，"
                + String.join("/", insecticideHits)
                + "对蜜蜂及授粉昆虫高毒，花期严禁喷施，务必避开盛花期（改在花前或谢花后施药）";
        findings.add(buildFinding(
                "BLOOM_BEE_TOXICITY",
                "花期施药伤蜂红线",
                "HIGH",
                allHits,
                notice
        ));
        notices.add(notice);
    }

    private void checkHarvestPhi(String query, String draft, List<Map<String, Object>> findings, List<String> notices) {
        String combined = query + "\n" + draft;
        List<String> harvestHits = findMatchedTerms(combined, HARVEST_STAGE_TERMS);
        if (harvestHits.isEmpty()) {
            return;
        }
        List<String> pesticideHits = findMatchedTerms(draft, CHEMICAL_PESTICIDE_TERMS);
        if (pesticideHits.isEmpty()) {
            return;
        }
        if (PHI_WARNING_PATTERN.matcher(draft).find()) {
            return;
        }

        List<String> allHits = new ArrayList<>();
        allHits.addAll(harvestHits);
        allHits.addAll(pesticideHits);

        String notice = "【采收期安全间隔期（PHI）】采收期使用化学农药须严格核对农药标签规定的安全间隔期并提前停药，防止农残超标";
        findings.add(buildFinding(
                "HARVEST_PHI_MISSING",
                "采收期安全间隔期红线",
                "HIGH",
                allHits,
                notice
        ));
        notices.add(notice);
    }

    private void checkCrossCropContamination(String targetCrop, String draft, List<Map<String, Object>> findings, List<String> notices) {
        if (!isPlumTarget(targetCrop)) {
            return;
        }
        List<String> citrusHits = findMatchedTerms(draft, CITRUS_CONTAMINATION_TERMS);
        if (citrusHits.isEmpty()) {
            return;
        }
        int totalCitrusOccurrences = countOccurrences(draft, CITRUS_CONTAMINATION_TERMS);
        int totalPlumOccurrences = countOccurrences(draft, List.of("脆李", "青脆李", "李子", "李树"));

        // Trigger when citrus terms appear repeatedly (>= 2) or when citrus is cited while plum is not mentioned at all
        boolean heavyCrossCropCitation = totalCitrusOccurrences >= 2 || (totalCitrusOccurrences >= 1 && totalPlumOccurrences == 0);
        if (!heavyCrossCropCitation) {
            return;
        }
        if (CROP_DIFFERENCE_PATTERN.matcher(draft).find()) {
            return;
        }

        String notice = "【跨作物核对提醒】当前目标作物为脆李，回答中较多引用了"
                + String.join("/", citrusHits)
                + "相关内容，核果类（脆李）与柑橘类在物候、耐药性及肥水管理上存在显著差异，请勿直接套用柑橘方案";
        findings.add(buildFinding(
                "CROSS_CROP_CONTAMINATION",
                "跨作物串库拦截",
                "MEDIUM",
                citrusHits,
                notice
        ));
        notices.add(notice);
    }

    private boolean isPlumTarget(String targetCrop) {
        if (targetCrop == null || targetCrop.isBlank()) {
            return false;
        }
        String lower = targetCrop.trim().toLowerCase(Locale.ROOT);
        for (String term : PLUM_TARGET_TERMS) {
            if (lower.contains(term)) {
                return true;
            }
        }
        return false;
    }

    private List<String> findMatchedTerms(String text, List<String> terms) {
        List<String> matched = new ArrayList<>();
        for (String term : terms) {
            if (text.contains(term)) {
                matched.add(term);
            }
        }
        return matched;
    }

    private int countOccurrences(String text, List<String> terms) {
        int count = 0;
        for (String term : terms) {
            int idx = 0;
            while ((idx = text.indexOf(term, idx)) != -1) {
                count++;
                idx += term.length();
            }
        }
        return count;
    }

    private Map<String, Object> buildFinding(
            String ruleCode,
            String ruleName,
            String severity,
            List<String> matchedTerms,
            String message) {
        Map<String, Object> finding = new LinkedHashMap<>();
        finding.put("ruleCode", ruleCode);
        finding.put("ruleName", ruleName);
        finding.put("severity", severity);
        finding.put("matchedTerms", List.copyOf(matchedTerms));
        finding.put("message", message);
        return finding;
    }

    /**
     * Structured audit outcome returned by {@link #auditAnswer(String, String, String)}.
     */
    public record CriticResult(
            boolean passed,
            String severity,
            List<Map<String, Object>> findings,
            String guardrailNotice
    ) {
        public static CriticResult ok() {
            return new CriticResult(true, "NONE", List.of(), "");
        }
    }
}
