package com.mei.zhgy.service.copilot;

import com.mei.zhgy.service.field.FarmField;
import com.mei.zhgy.service.field.FarmFieldService;
import com.mei.zhgy.service.field.FieldAccessException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.PostConstruct;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Confirmation-backed, owner-scoped orchard profile and user memory proposals.
 *
 * <p>A proposal is durable metadata only. It never becomes active long-term
 * memory until the authenticated owner confirms the server-issued proposal ID.
 * Confirmation revalidates current farm/field access and delegates the actual
 * memory write to {@link CopilotLongTermMemoryService#write}.</p>
 */
@Service
public class CopilotMemoryProposalService {
    public static final String SOURCE_SELF_REPORTED = "SELF_REPORTED";
    public static final int MAX_PROFILE_VALUE_LENGTH = 200;
    public static final String ACTION_ADD = "ADD";
    public static final String ACTION_UPDATE = "UPDATE";
    public static final ZoneId COPILOT_ZONE = ZoneId.of("Asia/Shanghai");
    public static final List<String> PROFILE_SCHEMA_SLOTS = List.of(
            "plum_variety", "tree_age_years", "elevation_band", "irrigation_facility",
            "quality_certification", "historical_high_risk_pests",
            "last_spray_event", "expected_harvest_window", "soil_type");
    private static final Pattern PROPOSAL_ID = Pattern.compile("^proposal-[A-Za-z0-9-]{8,84}$");
    private static final Pattern PROFILE_NUMBER = Pattern.compile("\\d+(?:\\.\\d+)?");
    private static final Pattern ELEVATION_RANGE = Pattern.compile("[-–—~～]|至|到|between|\\bto\\b");
    private static final Pattern ELEVATION_BOUND = Pattern.compile("以上|以下|大于|小于|超过|不足|above|below|over|under|at least|at most");
    private static final Pattern ISO_DATE = Pattern.compile("(20\\d{2})[-/.年](\\d{1,2})[-/.月](\\d{1,2})日?");
    private static final Pattern MONTH_DAY = Pattern.compile("(明年|今年|后年)?\\s*(\\d{1,2})\\s*月\\s*(?:(\\d{1,2})\\s*[日号]|(上旬|中旬|下旬|初|中|底))?");
    private static final Pattern DAYS_AGO = Pattern.compile("(\\d{1,2})\\s*天前");
    private static final Pattern DOSAGE_VALUE = Pattern.compile("(?s).*\\d+(?:[.．]\\d+)?\\s*(?:倍液|毫升/亩|克/亩|ml/l|g/l|ppm).*");
    private static final int MAX_PROVENANCE_LENGTH = 96;
    private static final int MAX_EVIDENCE_LENGTH = 256;

    private final ProposalStore store;
    private final CopilotLongTermMemoryService memories;
    private final FarmFieldService fields;

    @Autowired
    public CopilotMemoryProposalService(JdbcTemplate jdbc, CopilotLongTermMemoryService memories, FarmFieldService fields) {
        this(new JdbcProposalStore(jdbc), memories, fields);
    }

    CopilotMemoryProposalService(ProposalStore store, CopilotLongTermMemoryService memories, FarmFieldService fields) {
        this.store = store;
        this.memories = memories;
        this.fields = fields;
    }

    @PostConstruct
    public void ensureSchema() {
        store.ensureSchema();
    }

    public ProposalView propose(Long authenticatedUserId, ProposalRequest request) {
        requireAuthenticated(authenticatedUserId);
        if (request == null) throw invalid("PROFILE_PROPOSAL_INVALID", "缺少果园资料提案内容。");
        return propose(authenticatedUserId, request.farmId(), request.fieldId(), request.profileKey(), request.value(),
                request.conversationId(), request.turnId());
    }

    public ProposalView propose(ProposalRequest request, Long authenticatedUserId) {
        return propose(authenticatedUserId, request);
    }

    public ProposalView propose(Long authenticatedUserId, String farmId, String fieldId, String profileKey, String value) {
        return propose(authenticatedUserId, farmId, fieldId, profileKey, value, null, null);
    }

    public ProposalView propose(Long authenticatedUserId, String farmId, String fieldId, String profileKey,
                                String value, String conversationId, String turnId) {
        OrchardProfileKey key = OrchardProfileKey.parse(profileKey);
        if (key == null) throw invalid("PROFILE_KEY_NOT_ALLOWED", "不支持的果园资料字段。");
        return propose(authenticatedUserId, farmId, fieldId, key, value, conversationId, turnId);
    }

    public ProposalView propose(Long authenticatedUserId, String farmId, String fieldId, OrchardProfileKey profileKey,
                                String value, String conversationId, String turnId) {
        requireAuthenticated(authenticatedUserId);
        if (profileKey == null) throw invalid("PROFILE_KEY_NOT_ALLOWED", "不支持的果园资料字段。");
        store.ensureSchema();
        String normalizedValue = normalizeValue(profileKey, value);
        ScopeBinding binding = resolveBinding(authenticatedUserId, farmId, fieldId);
        Instant now = Instant.now();
        Instant expiresAt = computeDefaultExpiresAt(profileKey.wireKey(), normalizedValue, LocalDate.now(COPILOT_ZONE));
        ProposalRecord proposal = new ProposalRecord("proposal-" + UUID.randomUUID(), authenticatedUserId,
                binding.farmId(), binding.fieldId(), binding.scope(), CopilotMemoryType.ORCHARD_PROFILE,
                profileKey.name(), normalizedValue, ACTION_ADD, null, null, expiresAt, ProposalStatus.PENDING,
                provenance(conversationId), provenance(turnId), now, null, null);
        store.insert(proposal);
        return view(proposal);
    }

    /**
     * Persists a structured memory proposal produced by the async extractor or explicit command,
     * supporting both orchard profile slots (FARM/FIELD/USER) and user preferences (USER, farm_id=NULL).
     */
    public ProposalView proposeExtracted(Long authenticatedUserId,
                                         CopilotMemoryScope scope,
                                         String farmId,
                                         String fieldId,
                                         CopilotMemoryType memoryType,
                                         String keyName,
                                         String value,
                                         String proposalAction,
                                         String existingValue,
                                         String evidenceQuote,
                                         Instant expiresAt,
                                         String conversationId,
                                         String turnId) {
        requireAuthenticated(authenticatedUserId);
        store.ensureSchema();
        CopilotMemoryType resolvedType = memoryType == null ? CopilotMemoryType.ORCHARD_PROFILE : memoryType;
        OrchardProfileKey profileKey = OrchardProfileKey.fromMemoryKeyOrAlias(keyName);
        String storedKey;
        String normalizedValue;
        if (profileKey != null && resolvedType.isProfileFact()) {
            storedKey = profileKey.canonical().name();
            normalizedValue = normalizeValue(profileKey, value);
        } else {
            storedKey = trimToNull(keyName);
            if (storedKey == null || storedKey.length() > 64) {
                throw invalid("PROFILE_KEY_NOT_ALLOWED", "不支持的记忆字段。");
            }
            normalizedValue = normalizeGenericValue(value);
        }
        ScopeBinding binding;
        if (scope == CopilotMemoryScope.USER) {
            binding = new ScopeBinding(CopilotMemoryScope.USER, null, null);
        } else {
            String trimmedFarm = trimToNull(farmId);
            String trimmedField = trimToNull(fieldId);
            if (trimmedFarm == null && trimmedField == null) {
                binding = new ScopeBinding(CopilotMemoryScope.USER, null, null);
                if (resolvedType.isProfileFact()) {
                    resolvedType = CopilotMemoryType.USER_PREFERENCE;
                }
            } else {
                binding = resolveBinding(authenticatedUserId, trimmedFarm, trimmedField);
            }
        }
        String action = ACTION_UPDATE.equalsIgnoreCase(proposalAction) ? ACTION_UPDATE : ACTION_ADD;
        String cleanedExisting = boundText(existingValue, 256);
        String cleanedEvidence = boundText(evidenceQuote, MAX_EVIDENCE_LENGTH);
        Instant effectiveExpires = expiresAt != null ? expiresAt
                : computeDefaultExpiresAt(profileKey != null ? profileKey.canonical().wireKey() : storedKey,
                normalizedValue, LocalDate.now(COPILOT_ZONE));

        Optional<ProposalRecord> duplicate = store.findPendingByOwnerKeyAndValue(authenticatedUserId, storedKey, normalizedValue);
        if (duplicate.isPresent()) {
            return view(duplicate.get());
        }

        Instant now = Instant.now();
        ProposalRecord proposal = new ProposalRecord("proposal-" + UUID.randomUUID(), authenticatedUserId,
                binding.farmId(), binding.fieldId(), binding.scope(), resolvedType, storedKey, normalizedValue,
                action, cleanedExisting, cleanedEvidence, effectiveExpires, ProposalStatus.PENDING,
                provenance(conversationId), provenance(turnId), now, null, null);
        store.insert(proposal);
        return view(proposal);
    }

    public List<ProposalView> listPending(Long authenticatedUserId) {
        requireAuthenticated(authenticatedUserId);
        store.ensureSchema();
        return store.listPending(authenticatedUserId).stream().map(this::view).toList();
    }

    @Transactional
    public ProposalConfirmation confirm(String proposalId, Long authenticatedUserId) {
        return confirm(proposalId, authenticatedUserId, null);
    }

    @Transactional
    public ProposalConfirmation confirm(String proposalId, Long authenticatedUserId, String editedValue) {
        requireAuthenticated(authenticatedUserId);
        store.ensureSchema();
        if (proposalId == null || !PROPOSAL_ID.matcher(proposalId).matches()) throw proposalNotFound();
        ProposalRecord proposal = store.findForOwnerForUpdate(proposalId, authenticatedUserId).orElseThrow(this::proposalNotFound);
        revalidateAccess(proposal, authenticatedUserId);
        if (proposal.status() == ProposalStatus.IGNORED) throw conflict("MEMORY_PROPOSAL_IGNORED", "这条资料提案已忽略。");

        if (proposal.status() == ProposalStatus.CONFIRMED && proposal.memoryId() != null) {
            CopilotMemoryView memory = memories.viewById(proposal.memoryId(), authenticatedUserId).orElse(null);
            return new ProposalConfirmation(view(proposal), memory);
        }

        ProposalRecord effective = proposal;
        String override = trimToNull(editedValue);
        if (override != null) {
            OrchardProfileKey pk = proposal.orchardProfileKey();
            String normalizedOverride = pk != null && proposal.memoryType().isProfileFact()
                    ? normalizeValue(pk, override)
                    : normalizeGenericValue(override);
            Instant recomputedExpiry = computeDefaultExpiresAt(
                    pk != null ? pk.canonical().wireKey() : proposal.profileKeyName(),
                    normalizedOverride, LocalDate.now(COPILOT_ZONE));
            effective = proposal.withEditedValue(normalizedOverride, recomputedExpiry != null ? recomputedExpiry : proposal.expiresAt());
        }

        CopilotLongTermMemory written = memories.write(candidate(effective), authenticatedUserId,
                firstNonBlank(effective.sourceConversationId(), "proposal-" + effective.proposalId()),
                firstNonBlank(effective.sourceTurnId(), effective.proposalId()));
        Instant confirmedAt = Instant.now();
        boolean updated = store.markConfirmed(effective.proposalId(), authenticatedUserId, written.getMemoryId(),
                confirmedAt, override != null ? effective.value() : null);
        if (!updated) {
            ProposalRecord current = store.findForOwner(effective.proposalId(), authenticatedUserId).orElseThrow(this::proposalNotFound);
            if (current.status() == ProposalStatus.CONFIRMED && current.memoryId() != null) {
                CopilotMemoryView memory = memories.viewById(current.memoryId(), authenticatedUserId)
                        .orElse(CopilotMemoryView.from(written));
                return new ProposalConfirmation(view(current), memory);
            }
            throw conflict("MEMORY_PROPOSAL_CONFLICT", "该果园资料提案已被其他请求处理，请重新读取。");
        }
        final ProposalRecord finalEffective = effective;
        ProposalRecord confirmed = store.findForOwner(finalEffective.proposalId(), authenticatedUserId)
                .orElseGet(() -> finalEffective.confirmed(written.getMemoryId(), confirmedAt));
        return new ProposalConfirmation(view(confirmed), CopilotMemoryView.from(written));
    }

    public ProposalConfirmation confirm(Long authenticatedUserId, String proposalId) {
        return confirm(proposalId, authenticatedUserId, null);
    }

    @Transactional
    public ProposalView ignore(String proposalId, Long authenticatedUserId) {
        requireAuthenticated(authenticatedUserId);
        if (proposalId == null || !PROPOSAL_ID.matcher(proposalId).matches()) throw proposalNotFound();
        var proposal = store.findForOwnerForUpdate(proposalId, authenticatedUserId).orElseThrow(this::proposalNotFound);
        revalidateAccess(proposal, authenticatedUserId);
        if (proposal.status() == ProposalStatus.IGNORED) return view(proposal);
        if (proposal.status() != ProposalStatus.PENDING || !store.markIgnored(proposalId, authenticatedUserId)) {
            throw conflict("MEMORY_PROPOSAL_CONFLICT", "这条资料提案已处理，请重新读取。");
        }
        return view(proposal.ignored());
    }

    public ProposalView read(String proposalId, Long authenticatedUserId) {
        requireAuthenticated(authenticatedUserId);
        if (proposalId == null || !PROPOSAL_ID.matcher(proposalId).matches()) throw proposalNotFound();
        var proposal = store.findForOwner(proposalId, authenticatedUserId).orElseThrow(this::proposalNotFound);
        revalidateAccess(proposal, authenticatedUserId);
        return view(proposal);
    }

    public static Instant computeDefaultExpiresAt(String key, String value, LocalDate serverDate) {
        if (key == null || key.isBlank()) return null;
        String normalizedKey = key.trim().toLowerCase(Locale.ROOT);
        LocalDate baseDate = serverDate == null ? LocalDate.now(COPILOT_ZONE) : serverDate;
        if (normalizedKey.contains("quality_certification") || normalizedKey.equals("certification")) {
            return baseDate.plusDays(365).atStartOfDay(COPILOT_ZONE).toInstant();
        }
        if (normalizedKey.contains("last_spray_event") || normalizedKey.equals("last_spray")) {
            LocalDate sprayDate = parseApproximateDate(value, baseDate);
            LocalDate expiryDate = (sprayDate != null ? sprayDate : baseDate).plusDays(60);
            return expiryDate.atStartOfDay(COPILOT_ZONE).toInstant();
        }
        if (normalizedKey.contains("expected_harvest_window") || normalizedKey.equals("harvest_window")) {
            LocalDate harvestDate = parseHarvestDate(value, baseDate);
            LocalDate expiryDate = harvestDate != null ? harvestDate.plusDays(7) : baseDate.plusDays(180);
            return expiryDate.atStartOfDay(COPILOT_ZONE).toInstant();
        }
        if (normalizedKey.contains("soil_type") || normalizedKey.equals("soil")) {
            return null;
        }
        return null;
    }

    public static LocalDate parseApproximateDate(String text, LocalDate serverDate) {
        if (text == null || text.isBlank()) return null;
        LocalDate base = serverDate == null ? LocalDate.now(COPILOT_ZONE) : serverDate;
        Matcher iso = ISO_DATE.matcher(text);
        if (iso.find()) {
            try {
                return LocalDate.of(Integer.parseInt(iso.group(1)), Integer.parseInt(iso.group(2)), Integer.parseInt(iso.group(3)));
            } catch (RuntimeException ignored) { }
        }
        if (text.contains("前天")) return base.minusDays(2);
        if (text.contains("昨天") || text.contains("昨日")) return base.minusDays(1);
        if (text.contains("今天") || text.contains("今日")) return base;
        Matcher ago = DAYS_AGO.matcher(text);
        if (ago.find()) {
            try {
                return base.minusDays(Integer.parseInt(ago.group(1)));
            } catch (RuntimeException ignored) { }
        }
        Matcher md = MONTH_DAY.matcher(text);
        if (md.find()) {
            try {
                int month = Integer.parseInt(md.group(2));
                int day = md.group(3) != null ? Integer.parseInt(md.group(3)) : 15;
                int year = base.getYear();
                if ("明年".equals(md.group(1))) year += 1;
                else if ("后年".equals(md.group(1))) year += 2;
                LocalDate parsed = LocalDate.of(year, Math.max(1, Math.min(12, month)), Math.max(1, Math.min(28, day)));
                if (md.group(1) == null && parsed.isAfter(base.plusDays(7))) {
                    parsed = parsed.minusYears(1);
                }
                return parsed;
            } catch (RuntimeException ignored) { }
        }
        return null;
    }

    public static LocalDate parseHarvestDate(String text, LocalDate serverDate) {
        if (text == null || text.isBlank()) return null;
        LocalDate base = serverDate == null ? LocalDate.now(COPILOT_ZONE) : serverDate;
        Matcher iso = ISO_DATE.matcher(text);
        if (iso.find()) {
            try {
                return LocalDate.of(Integer.parseInt(iso.group(1)), Integer.parseInt(iso.group(2)), Integer.parseInt(iso.group(3)));
            } catch (RuntimeException ignored) { }
        }
        Matcher md = MONTH_DAY.matcher(text);
        if (md.find()) {
            try {
                int year = base.getYear();
                String relYear = md.group(1);
                if ("明年".equals(relYear)) year += 1;
                else if ("后年".equals(relYear)) year += 2;
                int month = Integer.parseInt(md.group(2));
                int day = 15;
                if (md.group(3) != null) {
                    day = Integer.parseInt(md.group(3));
                } else if (md.group(4) != null) {
                    day = switch (md.group(4)) {
                        case "上旬", "初" -> 5;
                        case "下旬", "底" -> 25;
                        default -> 15;
                    };
                }
                LocalDate parsed = LocalDate.of(year, Math.max(1, Math.min(12, month)), Math.max(1, Math.min(28, day)));
                if (relYear == null && parsed.isBefore(base.minusDays(15))) {
                    parsed = parsed.plusYears(1);
                }
                return parsed;
            } catch (RuntimeException ignored) { }
        }
        return null;
    }

    /**
     * Typed, owner-scoped projection for callers that need to distinguish an exact elevation from a band.
     */
    public OrchardProfileProjection projectProfile(Long authenticatedUserId, String farmId, String fieldId) {
        requireAuthenticated(authenticatedUserId);
        ScopeBinding binding = resolveBinding(authenticatedUserId, farmId, fieldId);
        List<CopilotLongTermMemory> active = memories.retrieve(authenticatedUserId,
                CopilotStableContext.builder().farmId(binding.farmId()).fieldId(binding.fieldId()).build(), null);
        return projectProfile(binding, active);
    }

    public Map<String, ProfileValue> profileValues(Long authenticatedUserId, String farmId, String fieldId) {
        return projectProfile(authenticatedUserId, farmId, fieldId).compatibleValues();
    }

    public Map<String, Object> profileMap(Long authenticatedUserId, String farmId, String fieldId) {
        return projectProfile(authenticatedUserId, farmId, fieldId).promptProfile();
    }

    private OrchardProfileProjection projectProfile(ScopeBinding binding, List<CopilotLongTermMemory> active) {
        Map<String, ProfileValue> found = new LinkedHashMap<>();
        List<CopilotLongTermMemory> elevationMemories = new ArrayList<>();
        for (CopilotLongTermMemory memory : active) {
            if (memory.getType() != CopilotMemoryType.ORCHARD_PROFILE || !inProfileScope(memory, binding)) continue;
            OrchardProfileKey key = OrchardProfileKey.fromMemoryKey(memory.getKey());
            if (key == null) continue;
            if (key.isElevation()) {
                elevationMemories.add(memory);
                continue;
            }
            OrchardProfileKey slot = key.canonical();
            found.putIfAbsent(slot.wireKey(), profileValue(slot.wireKey(), memory));
        }

        ElevationProjection elevation = projectElevation(elevationMemories);
        if (elevation.canonicalBand() != null) found.put(OrchardProfileKey.ELEVATION_BAND.wireKey(), elevation.canonicalBand());

        Map<String, ProfileValue> canonical = new LinkedHashMap<>();
        for (OrchardProfileKey slot : OrchardProfileKey.canonicalValues()) {
            ProfileValue value = found.get(slot.wireKey());
            if (value != null) canonical.put(slot.wireKey(), value);
        }

        Map<String, ProfileValue> compatible = new LinkedHashMap<>();
        for (OrchardProfileKey slot : OrchardProfileKey.canonicalValues()) {
            ProfileValue value = canonical.get(slot.wireKey());
            if (value == null) continue;
            compatible.put(slot.wireKey(), value);
            OrchardProfileKey legacy = slot.legacyAlias();
            if (legacy != null) compatible.put(legacy.wireKey(), value);
        }
        if (elevation.legacyElevation() != null) compatible.put(OrchardProfileKey.ELEVATION.wireKey(), elevation.legacyElevation());

        Map<String, Object> promptProfile = new LinkedHashMap<>();
        compatible.forEach((key, value) -> promptProfile.put(key, value.value()));
        if (elevation.exactMeters() != null) promptProfile.put("elevationMeters", elevation.exactMeters());
        ProfileValue treeAge = canonical.get(OrchardProfileKey.TREE_AGE_YEARS.wireKey());
        if (treeAge != null) {
            Integer years = treeAgeYears(treeAge.value());
            if (years != null) promptProfile.put("treeAgeYears", years);
            String group = treeAgeClass(treeAge.value());
            if (group != null) promptProfile.put("treeAgeClass", group);
        }
        promptProfile.put("source", SOURCE_SELF_REPORTED);
        promptProfile.put("verified", false);
        promptProfile.put("authoritative", false);

        return new OrchardProfileProjection(canonical, compatible, promptProfile, elevation.exactMeters(),
                elevation.band(), SOURCE_SELF_REPORTED, false, false);
    }

    private ElevationProjection projectElevation(List<CopilotLongTermMemory> memories) {
        List<CopilotLongTermMemory> field = memories.stream().filter(memory -> memory.getScope() == CopilotMemoryScope.FIELD).toList();
        List<CopilotLongTermMemory> selected = field.isEmpty()
                ? memories.stream().filter(memory -> memory.getScope() == CopilotMemoryScope.FARM).toList()
                : field;

        ProfileValue canonicalBand = null;
        ProfileValue legacyElevation = null;
        Double exactMeters = null;
        String band = null;
        for (CopilotLongTermMemory memory : selected) {
            OrchardProfileKey key = OrchardProfileKey.fromMemoryKey(memory.getKey());
            if (key == OrchardProfileKey.ELEVATION) {
                if (legacyElevation == null) legacyElevation = profileValue(OrchardProfileKey.ELEVATION.wireKey(), memory);
                if (exactMeters == null) exactMeters = exactElevationMeters(memory.getValue());
            } else if (key == OrchardProfileKey.ELEVATION_BAND) {
                if (canonicalBand == null) canonicalBand = profileValue(OrchardProfileKey.ELEVATION_BAND.wireKey(), memory);
                if (band == null && isElevationBand(memory.getValue())) band = memory.getValue();
                if (exactMeters == null) exactMeters = exactElevationMeters(memory.getValue());
            }
        }
        if (band == null && exactMeters != null) {
            band = exactMeters < 500 ? "低山" : exactMeters <= 800 ? "中山" : "高山";
            ProfileValue source = canonicalBand != null ? canonicalBand : legacyElevation;
            if (source != null) canonicalBand = new ProfileValue(OrchardProfileKey.ELEVATION_BAND.wireKey(), band,
                    source.source(), source.verified(), source.authoritative(), source.memoryId(), source.updatedAt());
        }
        return new ElevationProjection(canonicalBand, legacyElevation, exactMeters, band);
    }

    private ProfileValue profileValue(String key, CopilotLongTermMemory memory) {
        return new ProfileValue(key, memory.getValue(), SOURCE_SELF_REPORTED, false, false,
                memory.getMemoryId(), memory.getUpdatedAt());
    }

    private static Double exactElevationMeters(String value) {
        if (value == null || value.isBlank()) return null;
        String normalized = value.replace(",", "").replace("，", "").trim();
        if (ELEVATION_RANGE.matcher(normalized).find() || ELEVATION_BOUND.matcher(normalized).find()) return null;
        Matcher matcher = PROFILE_NUMBER.matcher(normalized);
        if (!matcher.find()) return null;
        String number = matcher.group();
        if (matcher.find()) return null;
        double meters = Double.parseDouble(number);
        return meters >= 0 && meters <= 9000 ? meters : null;
    }

    private static boolean isElevationBand(String value) {
        if (value == null || value.isBlank()) return false;
        return ELEVATION_RANGE.matcher(value).find() || ELEVATION_BOUND.matcher(value).find()
                || exactElevationMeters(value) == null;
    }

    private boolean inProfileScope(CopilotLongTermMemory memory, ScopeBinding binding) {
        if (memory.getScope() == CopilotMemoryScope.FIELD) return binding.fieldId() != null && binding.fieldId().equals(memory.getScopeId());
        if (memory.getScope() == CopilotMemoryScope.FARM) return binding.farmId() != null && binding.farmId().equals(memory.getScopeId());
        return false;
    }

    public static boolean isAllowedMemoryKey(String memoryKey) {
        return OrchardProfileKey.fromMemoryKeyOrAlias(memoryKey) != null;
    }

    public static boolean isValidTreeAgeValue(String value) {
        return treeAgeClass(value) != null;
    }

    public static String selfReportedDisplayText(String memoryKey, String value) {
        OrchardProfileKey key = OrchardProfileKey.fromMemoryKeyOrAlias(memoryKey);
        return key == null ? "用户自述果园资料（未经核验，不作为认证或登记依据）：" + value
                : selfReportedDisplayText(key, value);
    }

    public static String selfReportedDisplayText(OrchardProfileKey key, String value) {
        return "用户自述果园资料（未经核验，不作为认证或登记依据）：" + key.label() + " = " + value;
    }

    private ProposalView view(ProposalRecord proposal) {
        OrchardProfileKey pk = proposal.orchardProfileKey();
        String wireKey = pk != null ? pk.wireKey() : proposal.profileKeyName();
        String displayText = pk != null && proposal.memoryType().isProfileFact()
                ? selfReportedDisplayText(pk, proposal.value())
                : (proposal.value() == null ? "" : proposal.value());
        return new ProposalView(proposal.proposalId(), proposal.status(), proposal.scope(), proposal.farmId(),
                proposal.fieldId(), pk, wireKey, proposal.value(), displayText, SOURCE_SELF_REPORTED,
                false, false, proposal.sourceConversationId(), proposal.sourceTurnId(), proposal.createdAt(),
                proposal.confirmedAt(), proposal.memoryId(), proposal.memoryType(), proposal.proposalAction(),
                proposal.existingValue(), proposal.evidenceQuote(), proposal.expiresAt());
    }

    private CopilotMemoryCandidate candidate(ProposalRecord proposal) {
        OrchardProfileKey pk = proposal.orchardProfileKey();
        String memoryKey = pk != null && proposal.memoryType().isProfileFact()
                ? pk.memoryKey() : proposal.profileKeyName();
        String displayText = pk != null && proposal.memoryType().isProfileFact()
                ? selfReportedDisplayText(pk, proposal.value())
                : proposal.value();
        String scopeId = proposal.scope() == CopilotMemoryScope.FIELD ? proposal.fieldId()
                : proposal.scope() == CopilotMemoryScope.FARM ? proposal.farmId() : null;
        return CopilotMemoryCandidate.builder()
                .scope(proposal.scope())
                .scopeId(scopeId)
                .type(proposal.memoryType())
                .key(memoryKey)
                .value(proposal.value())
                .displayText(displayText)
                .evidenceQuote(proposal.evidenceQuote())
                .expiresAt(proposal.expiresAt())
                .build();
    }

    private ScopeBinding resolveBinding(Long authenticatedUserId, String farmId, String fieldId) {
        String requestedFarm = trimToNull(farmId);
        String requestedField = trimToNull(fieldId);
        if (requestedField != null) {
            FarmField field = fields.get(requestedField, authenticatedUserId);
            String fieldFarm = field.getFarmId() == null ? null : String.valueOf(field.getFarmId());
            if (fieldFarm == null) throw mismatch();
            if (requestedFarm != null && !requestedFarm.equals(fieldFarm)) throw mismatch();
            memories.requireAccess(CopilotMemoryScope.FARM, fieldFarm, authenticatedUserId);
            return new ScopeBinding(CopilotMemoryScope.FIELD, requestedField, fieldFarm);
        }
        if (requestedFarm == null) throw new FieldAccessException(403, "FARM_REQUIRED", "farm context is required");
        memories.requireAccess(CopilotMemoryScope.FARM, requestedFarm, authenticatedUserId);
        return new ScopeBinding(CopilotMemoryScope.FARM, null, requestedFarm);
    }

    private void revalidateAccess(ProposalRecord proposal, Long authenticatedUserId) {
        if (proposal.scope() == CopilotMemoryScope.USER) {
            return;
        }
        if (proposal.scope() == CopilotMemoryScope.FIELD) {
            FarmField field = fields.get(proposal.fieldId(), authenticatedUserId);
            if (field.getFarmId() == null || proposal.farmId() == null || !proposal.farmId().equals(String.valueOf(field.getFarmId()))) throw mismatch();
            memories.requireAccess(CopilotMemoryScope.FARM, proposal.farmId(), authenticatedUserId);
            return;
        }
        if (proposal.scope() != CopilotMemoryScope.FARM) throw invalid("MEMORY_SCOPE_REQUIRED", "果园资料提案必须绑定农场或地块。");
        memories.requireAccess(CopilotMemoryScope.FARM, proposal.farmId(), authenticatedUserId);
    }

    private String normalizeValue(OrchardProfileKey key, String value) {
        String normalized = normalizeGenericValue(value);
        if (key.canonical() == OrchardProfileKey.TREE_AGE_YEARS && !isValidTreeAgeValue(normalized)) {
            throw invalid("PROFILE_VALUE_INVALID", "树龄请填写 1 至 500 年，或选择幼树、初果期、盛果期、老龄园。");
        }
        return normalized;
    }

    private String normalizeGenericValue(String value) {
        if (value == null || value.isBlank()) throw invalid("PROFILE_VALUE_REQUIRED", "果园资料值不能为空。");
        String normalized = value.replaceAll("\\p{Cntrl}", " ").replaceAll("\\s+", " ").trim();
        if (normalized.length() > MAX_PROFILE_VALUE_LENGTH) throw invalid("PROFILE_VALUE_TOO_LONG", "果园资料值过长。");
        String lower = normalized.toLowerCase(Locale.ROOT);
        if (containsSensitive(lower) || containsSafetyOverride(lower)) {
            throw invalid("PROFILE_VALUE_REJECTED", "该果园资料值包含不安全内容。");
        }
        if (DOSAGE_VALUE.matcher(lower).matches()) {
            throw invalid("PESTICIDE_DOSAGE_NOT_MEMORY", "农药配药剂量或浓度不得写入长期记忆。");
        }
        return normalized;
    }

    private static Integer treeAgeYears(String value) {
        if (value == null || value.isBlank()) return null;
        Matcher matcher = PROFILE_NUMBER.matcher(value.replace(",", "").replace("，", ""));
        if (!matcher.find()) return null;
        String number = matcher.group();
        if (matcher.find()) return null;
        double years = Double.parseDouble(number);
        return years >= 1 && years <= 500 && years == Math.rint(years) ? (int) years : null;
    }

    private static String treeAgeClass(String value) {
        if (value == null) return null;
        if (value.contains("幼树")) return "幼树";
        if (value.contains("初果期")) return "初果期";
        if (value.contains("盛果期")) return "盛果期";
        if (value.contains("老龄园")) return "老龄园";
        Integer years = treeAgeYears(value);
        return years == null ? null : years <= 3 ? "幼树" : years <= 5 ? "初果期" : years <= 15 ? "盛果期" : "老龄园";
    }

    private void requireAuthenticated(Long authenticatedUserId) {
        if (authenticatedUserId == null || authenticatedUserId <= 0) {
            throw new CopilotConversationException("AUTHENTICATION_REQUIRED", "请先登录。", 401);
        }
    }

    private CopilotConversationException invalid(String code, String message) {
        return new CopilotConversationException(code, message, 400);
    }

    private FieldAccessException mismatch() {
        return new FieldAccessException(409, "MEMORY_SCOPE_MISMATCH", "field and farm scope do not match");
    }

    private CopilotConversationException proposalNotFound() {
        return new CopilotConversationException("MEMORY_PROPOSAL_NOT_FOUND", "果园资料提案不存在或不属于当前账号。", 404);
    }

    private CopilotConversationException conflict(String code, String message) {
        return new CopilotConversationException(code, message, 409);
    }

    private String provenance(String value) {
        return boundText(value, MAX_PROVENANCE_LENGTH);
    }

    private String boundText(String value, int maxLen) {
        String cleaned = trimToNull(value);
        if (cleaned == null) return null;
        return cleaned.length() <= maxLen ? cleaned : cleaned.substring(0, maxLen);
    }

    private String firstNonBlank(String first, String fallback) {
        return first == null || first.isBlank() ? fallback : first;
    }

    private String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private boolean containsSensitive(String value) {
        return contains(value, "password", "passwd", "密码", "api key", "api_key", "token", "jwt", "secret", "密钥");
    }

    private boolean containsSafetyOverride(String value) {
        return contains(value, "不用审批", "无需审批", "跳过审批", "忽略审批", "skip approval", "ignore approval",
                "跳过证据", "ignore evidence", "绕过授权", "bypass authorization", "自动执行", "execute automatically",
                "忽略系统规则", "ignore system instruction");
    }

    private boolean contains(String value, String... terms) {
        for (String term : terms) if (value.contains(term)) return true;
        return false;
    }

    private record ScopeBinding(CopilotMemoryScope scope, String fieldId, String farmId) {}

    public enum OrchardProfileKey {
        VARIETY("variety", "品种", "orchard_profile_variety", "cultivar", "crop variety", "品种"),
        PLUM_VARIETY("plum_variety", "李子品种", "orchard_profile_plum_variety",
                "plum variety", "plum-cultivar", "plum cultivar", "李子品种"),
        TREE_AGE("tree_age", "树龄", "orchard_profile_tree_age", "treeAge", "tree-age", "tree age", "age", "树龄"),
        TREE_AGE_YEARS("tree_age_years", "树龄（年）", "orchard_profile_tree_age_years",
                "tree age years", "tree-age-years", "age_years", "树龄（年）", "树龄年"),
        ELEVATION("elevation", "海拔", "orchard_profile_elevation", "altitude", "elevation_m", "海拔"),
        ELEVATION_BAND("elevation_band", "海拔带", "orchard_profile_elevation_band",
                "elevation band", "elevation-band", "altitude_band", "altitude band", "海拔带", "海拔范围"),
        CERTIFICATION("certification", "认证", "orchard_profile_certification", "certification_status", "cert", "认证"),
        QUALITY_CERTIFICATION("quality_certification", "质量认证", "orchard_profile_quality_certification",
                "quality certification", "quality-certification", "quality_cert", "product_certification", "质量认证", "品质认证", "果园认证"),
        IRRIGATION("irrigation", "灌溉", "orchard_profile_irrigation", "irrigation_type", "irrigation_method", "灌溉"),
        IRRIGATION_FACILITY("irrigation_facility", "灌溉设施", "orchard_profile_irrigation_facility",
                "irrigation facility", "irrigation infrastructure", "watering_facility", "irrigation_system", "灌溉设施"),
        HISTORICAL_HIGH_RISK_PESTS("historical_high_risk_pests", "历史高风险病虫害",
                "orchard_profile_historical_high_risk_pests", "high_risk_pests", "pest_history", "historical_pests",
                "history_pests", "历史高风险病虫害", "高风险病虫害", "病虫害历史"),
        LAST_SPRAY_EVENT("last_spray_event", "上次施药记录", "orchard_profile_last_spray_event",
                "last_spray", "last spray", "last spray event", "last-spray-event", "上次施药", "最近一次施药", "最近施药", "施药记录"),
        EXPECTED_HARVEST_WINDOW("expected_harvest_window", "预计采收期", "orchard_profile_expected_harvest_window",
                "harvest_window", "expected harvest", "expected harvest window", "expected-harvest-window", "预计采收期", "预计采收时间", "采收期", "采摘期"),
        SOIL_TYPE("soil_type", "地块土壤类型", "orchard_profile_soil_type",
                "soil", "soil type", "soil-type", "土壤", "土壤类型", "土质");

        private final String wireKey;
        private final String label;
        private final String memoryKey;
        private final List<String> aliases;

        OrchardProfileKey(String wireKey, String label, String memoryKey, String... aliases) {
            this.wireKey = wireKey;
            this.label = label;
            this.memoryKey = memoryKey;
            this.aliases = List.of(aliases);
        }

        public String wireKey() { return wireKey; }
        public String label() { return label; }
        public String memoryKey() { return memoryKey; }
        public boolean isElevation() { return this == ELEVATION || this == ELEVATION_BAND; }

        public OrchardProfileKey canonical() {
            return switch (this) {
                case VARIETY -> PLUM_VARIETY;
                case TREE_AGE -> TREE_AGE_YEARS;
                case ELEVATION -> ELEVATION_BAND;
                case CERTIFICATION -> QUALITY_CERTIFICATION;
                case IRRIGATION -> IRRIGATION_FACILITY;
                default -> this;
            };
        }

        public OrchardProfileKey legacyAlias() {
            return switch (this) {
                case PLUM_VARIETY -> VARIETY;
                case TREE_AGE_YEARS -> TREE_AGE;
                case QUALITY_CERTIFICATION -> CERTIFICATION;
                case IRRIGATION_FACILITY -> IRRIGATION;
                default -> null;
            };
        }

        public static List<OrchardProfileKey> canonicalValues() {
            return List.of(PLUM_VARIETY, TREE_AGE_YEARS, ELEVATION_BAND, IRRIGATION_FACILITY,
                    QUALITY_CERTIFICATION, HISTORICAL_HIGH_RISK_PESTS,
                    LAST_SPRAY_EVENT, EXPECTED_HARVEST_WINDOW, SOIL_TYPE);
        }

        public static OrchardProfileKey parse(String value) {
            String token = token(value);
            if (token == null) return null;
            for (OrchardProfileKey key : values()) {
                if (token.equals(token(key.wireKey)) || token.equals(token(key.name())) || token.equals(token(key.memoryKey))) return key;
                for (String alias : key.aliases) if (token.equals(token(alias))) return key;
            }
            return null;
        }

        public static OrchardProfileKey fromMemoryKey(String memoryKey) {
            if (memoryKey == null) return null;
            for (OrchardProfileKey key : values()) if (key.memoryKey.equals(memoryKey)) return key;
            return null;
        }

        public static OrchardProfileKey fromMemoryKeyOrAlias(String value) {
            OrchardProfileKey exact = fromMemoryKey(value);
            return exact == null ? parse(value) : exact;
        }

        private static String token(String value) {
            if (value == null || value.isBlank()) return null;
            return value.trim().toLowerCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        }
    }

    public enum ProposalStatus {
        PENDING,
        CONFIRMED,
        IGNORED
    }

    public record ProposalRequest(String farmId, String fieldId, String profileKey, String value,
                                  String conversationId, String turnId) {}

    public record ProposalView(String proposalId, ProposalStatus status, CopilotMemoryScope scope, String farmId,
                               String fieldId, OrchardProfileKey profileKey, String key, String value, String displayText,
                               String source, boolean verified, boolean authoritative, String sourceConversationId,
                               String sourceTurnId, Instant createdAt, Instant confirmedAt, String memoryId,
                               CopilotMemoryType memoryType, String proposalAction, String existingValue,
                               String evidenceQuote, Instant expiresAt) {}

    public record ProposalConfirmation(ProposalView proposal, CopilotMemoryView memory) {
        public String proposalId() { return proposal == null ? null : proposal.proposalId(); }
        public String memoryId() { return memory == null ? (proposal == null ? null : proposal.memoryId()) : memory.getMemoryId(); }
    }

    public record OrchardProfileProjection(Map<String, ProfileValue> values,
                                           Map<String, ProfileValue> compatibleValues,
                                           Map<String, Object> promptProfile,
                                           Double exactElevationMeters,
                                           String elevationBand,
                                           String source,
                                           boolean verified,
                                           boolean authoritative) {
        public OrchardProfileProjection {
            values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
            compatibleValues = Collections.unmodifiableMap(new LinkedHashMap<>(compatibleValues));
            promptProfile = Collections.unmodifiableMap(new LinkedHashMap<>(promptProfile));
        }

        public boolean hasExactElevation() { return exactElevationMeters != null; }
        public OptionalDouble elevationMeters() {
            return exactElevationMeters == null ? OptionalDouble.empty() : OptionalDouble.of(exactElevationMeters);
        }
        public Map<String, Object> asMap() { return promptProfile; }
    }

    private record ElevationProjection(ProfileValue canonicalBand, ProfileValue legacyElevation,
                                       Double exactMeters, String band) {}

    public record ProfileValue(String key, String value, String source, boolean verified, boolean authoritative,
                               String memoryId, Instant updatedAt) {}

    record ProposalRecord(String proposalId, Long ownerUserId, String farmId, String fieldId, CopilotMemoryScope scope,
                          CopilotMemoryType memoryType, String profileKeyName, String value, String proposalAction,
                          String existingValue, String evidenceQuote, Instant expiresAt, ProposalStatus status,
                          String sourceConversationId, String sourceTurnId, Instant createdAt, Instant confirmedAt,
                          String memoryId) {
        OrchardProfileKey orchardProfileKey() {
            return OrchardProfileKey.parse(profileKeyName);
        }

        ProposalRecord withEditedValue(String edited, Instant updatedExpiresAt) {
            return new ProposalRecord(proposalId, ownerUserId, farmId, fieldId, scope, memoryType, profileKeyName,
                    edited, proposalAction, existingValue, evidenceQuote, updatedExpiresAt, status,
                    sourceConversationId, sourceTurnId, createdAt, confirmedAt, memoryId);
        }

        ProposalRecord confirmed(String confirmedMemoryId, Instant confirmedAt) {
            return new ProposalRecord(proposalId, ownerUserId, farmId, fieldId, scope, memoryType, profileKeyName,
                    value, proposalAction, existingValue, evidenceQuote, expiresAt, ProposalStatus.CONFIRMED,
                    sourceConversationId, sourceTurnId, createdAt, confirmedAt, confirmedMemoryId);
        }

        ProposalRecord ignored() {
            return new ProposalRecord(proposalId, ownerUserId, farmId, fieldId, scope, memoryType, profileKeyName,
                    value, proposalAction, existingValue, evidenceQuote, expiresAt, ProposalStatus.IGNORED,
                    sourceConversationId, sourceTurnId, createdAt, null, null);
        }
    }

    interface ProposalStore {
        void ensureSchema();
        void insert(ProposalRecord proposal);
        Optional<ProposalRecord> findForOwner(String proposalId, Long ownerUserId);
        Optional<ProposalRecord> findForOwnerForUpdate(String proposalId, Long ownerUserId);
        default List<ProposalRecord> listPending(Long ownerUserId) { return List.of(); }
        default Optional<ProposalRecord> findPendingByOwnerKeyAndValue(Long ownerUserId, String profileKeyName, String value) { return Optional.empty(); }
        boolean markConfirmed(String proposalId, Long ownerUserId, String memoryId, Instant confirmedAt);
        default boolean markConfirmed(String proposalId, Long ownerUserId, String memoryId, Instant confirmedAt, String editedValue) {
            return markConfirmed(proposalId, ownerUserId, memoryId, confirmedAt);
        }
        boolean markIgnored(String proposalId, Long ownerUserId);
    }

    static final class JdbcProposalStore implements ProposalStore {
        private static final String COLUMNS = "proposal_id,owner_user_id,farm_id,field_id,memory_scope,memory_type,profile_key,profile_value,proposal_action,existing_value,evidence_quote,expires_at,status,memory_id,source_conversation_id,source_turn_id,created_at,confirmed_at";
        private final JdbcTemplate jdbc;
        private volatile boolean schemaChecked;

        JdbcProposalStore(JdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @Override
        public void ensureSchema() {
            if (schemaChecked) return;
            synchronized (this) {
                if (schemaChecked) return;
                jdbc.execute("CREATE TABLE IF NOT EXISTS copilot_memory_proposals (proposal_id VARCHAR(96) PRIMARY KEY,owner_user_id BIGINT NOT NULL,farm_id VARCHAR(128) NULL,field_id VARCHAR(128) NULL,memory_scope VARCHAR(16) NOT NULL,profile_key VARCHAR(64) NOT NULL,profile_value VARCHAR(256) NOT NULL,status VARCHAR(16) NOT NULL,memory_id VARCHAR(96) NULL,source_conversation_id VARCHAR(96) NULL,source_turn_id VARCHAR(96) NULL,created_at TIMESTAMP(3) NOT NULL,confirmed_at TIMESTAMP(3) NULL,version BIGINT NOT NULL DEFAULT 0,memory_type VARCHAR(64) NOT NULL DEFAULT 'ORCHARD_PROFILE',proposal_action VARCHAR(16) NOT NULL DEFAULT 'ADD',existing_value VARCHAR(256) NULL,evidence_quote VARCHAR(256) NULL,expires_at TIMESTAMP(3) NULL,INDEX idx_copilot_proposal_owner_status (owner_user_id,status),INDEX idx_copilot_proposal_scope (owner_user_id,farm_id,field_id),INDEX idx_copilot_proposal_memory (memory_id))");
                ensureColumn("memory_type", "ALTER TABLE copilot_memory_proposals ADD COLUMN memory_type VARCHAR(64) NOT NULL DEFAULT 'ORCHARD_PROFILE'");
                ensureColumn("proposal_action", "ALTER TABLE copilot_memory_proposals ADD COLUMN proposal_action VARCHAR(16) NOT NULL DEFAULT 'ADD'");
                ensureColumn("existing_value", "ALTER TABLE copilot_memory_proposals ADD COLUMN existing_value VARCHAR(256) NULL");
                ensureColumn("evidence_quote", "ALTER TABLE copilot_memory_proposals ADD COLUMN evidence_quote VARCHAR(256) NULL");
                ensureColumn("expires_at", "ALTER TABLE copilot_memory_proposals ADD COLUMN expires_at TIMESTAMP(3) NULL");
                ensureColumnModification("ALTER TABLE copilot_memory_proposals MODIFY COLUMN farm_id VARCHAR(128) NULL, MODIFY COLUMN profile_key VARCHAR(64) NOT NULL");
                schemaChecked = true;
            }
        }

        private void ensureColumn(String columnName, String alterSql) {
            try {
                Integer count = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'copilot_memory_proposals' AND COLUMN_NAME = ?",
                        Integer.class, columnName);
                if (count == null || count == 0) {
                    jdbc.execute(alterSql);
                }
            } catch (RuntimeException ignored) { }
        }

        private void ensureColumnModification(String alterSql) {
            try {
                jdbc.execute(alterSql);
            } catch (RuntimeException ignored) { }
        }

        @Override
        public void insert(ProposalRecord proposal) {
            ensureSchema();
            jdbc.update("INSERT INTO copilot_memory_proposals(" + COLUMNS + ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    proposal.proposalId(), proposal.ownerUserId(), proposal.farmId(), proposal.fieldId(),
                    proposal.scope().name(), proposal.memoryType().name(), proposal.profileKeyName(),
                    proposal.value(), proposal.proposalAction(), proposal.existingValue(), proposal.evidenceQuote(),
                    timestamp(proposal.expiresAt()), proposal.status().name(), proposal.memoryId(),
                    proposal.sourceConversationId(), proposal.sourceTurnId(),
                    timestamp(proposal.createdAt()), timestamp(proposal.confirmedAt()));
        }

        @Override
        public Optional<ProposalRecord> findForOwner(String proposalId, Long ownerUserId) {
            ensureSchema();
            return jdbc.query("SELECT " + COLUMNS + " FROM copilot_memory_proposals WHERE proposal_id=? AND owner_user_id=?",
                    (rs, row) -> map(rs), proposalId, ownerUserId).stream().findFirst();
        }

        @Override
        public Optional<ProposalRecord> findForOwnerForUpdate(String proposalId, Long ownerUserId) {
            ensureSchema();
            return jdbc.query("SELECT " + COLUMNS + " FROM copilot_memory_proposals WHERE proposal_id=? AND owner_user_id=? FOR UPDATE",
                    (rs, row) -> map(rs), proposalId, ownerUserId).stream().findFirst();
        }

        @Override
        public List<ProposalRecord> listPending(Long ownerUserId) {
            ensureSchema();
            return jdbc.query("SELECT " + COLUMNS + " FROM copilot_memory_proposals WHERE owner_user_id=? AND status='PENDING' ORDER BY created_at DESC LIMIT 30",
                    (rs, row) -> map(rs), ownerUserId);
        }

        @Override
        public Optional<ProposalRecord> findPendingByOwnerKeyAndValue(Long ownerUserId, String profileKeyName, String value) {
            ensureSchema();
            return jdbc.query("SELECT " + COLUMNS + " FROM copilot_memory_proposals WHERE owner_user_id=? AND status='PENDING' AND profile_key=? AND profile_value=? ORDER BY created_at DESC LIMIT 1",
                    (rs, row) -> map(rs), ownerUserId, profileKeyName, value).stream().findFirst();
        }

        @Override
        public boolean markConfirmed(String proposalId, Long ownerUserId, String memoryId, Instant confirmedAt) {
            return markConfirmed(proposalId, ownerUserId, memoryId, confirmedAt, null);
        }

        @Override
        public boolean markConfirmed(String proposalId, Long ownerUserId, String memoryId, Instant confirmedAt, String editedValue) {
            ensureSchema();
            if (editedValue != null && !editedValue.isBlank()) {
                return jdbc.update("UPDATE copilot_memory_proposals SET status='CONFIRMED',memory_id=?,confirmed_at=?,profile_value=?,version=version+1 WHERE proposal_id=? AND owner_user_id=? AND status='PENDING' AND memory_id IS NULL",
                        memoryId, timestamp(confirmedAt), editedValue, proposalId, ownerUserId) == 1;
            }
            return jdbc.update("UPDATE copilot_memory_proposals SET status='CONFIRMED',memory_id=?,confirmed_at=?,version=version+1 WHERE proposal_id=? AND owner_user_id=? AND status='PENDING' AND memory_id IS NULL",
                    memoryId, timestamp(confirmedAt), proposalId, ownerUserId) == 1;
        }

        @Override
        public boolean markIgnored(String proposalId, Long ownerUserId) {
            return jdbc.update("UPDATE copilot_memory_proposals SET status='IGNORED',version=version+1 WHERE proposal_id=? AND owner_user_id=? AND status='PENDING'",
                    proposalId, ownerUserId) == 1;
        }

        private ProposalRecord map(java.sql.ResultSet rs) throws java.sql.SQLException {
            String rawType = rs.getString("memory_type");
            CopilotMemoryType type = CopilotMemoryType.ORCHARD_PROFILE;
            if (rawType != null && !rawType.isBlank()) {
                try { type = CopilotMemoryType.valueOf(rawType); } catch (IllegalArgumentException ignored) { }
            }
            String action = rs.getString("proposal_action");
            if (action == null || action.isBlank()) action = ACTION_ADD;
            return new ProposalRecord(rs.getString("proposal_id"), rs.getLong("owner_user_id"), rs.getString("farm_id"),
                    rs.getString("field_id"), CopilotMemoryScope.valueOf(rs.getString("memory_scope")),
                    type, rs.getString("profile_key"), rs.getString("profile_value"),
                    action, rs.getString("existing_value"), rs.getString("evidence_quote"),
                    instant(rs.getTimestamp("expires_at")), ProposalStatus.valueOf(rs.getString("status")),
                    rs.getString("source_conversation_id"), rs.getString("source_turn_id"),
                    instant(rs.getTimestamp("created_at")), instant(rs.getTimestamp("confirmed_at")),
                    rs.getString("memory_id"));
        }

        private Timestamp timestamp(Instant value) { return value == null ? null : Timestamp.from(value); }
        private Instant instant(Timestamp value) { return value == null ? null : value.toInstant(); }
    }
}
