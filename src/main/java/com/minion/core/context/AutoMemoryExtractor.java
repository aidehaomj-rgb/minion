package com.minion.core.context;

import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Deterministic turn-end candidate extraction.
 *
 * <p>This is deliberately not an LLM call: it works offline, is cheap enough to run after a turn,
 * and never promotes a statement to verified memory. Every result remains a reviewable candidate.</p>
 */
public final class AutoMemoryExtractor {

    public static final class Candidate {
        public String type, text, evidenceQuote, trigger;
        public double confidence;
    }

    public static final class Signal {
        public String tool, result;
        public boolean success;
        public long time;
    }

    public static final class Turn {
        public String objective, latestRequirement;
        public boolean completed, automatic;
        public int rounds;
        public List<Signal> evidence = new ArrayList<Signal>();
        public List<String> artifacts = new ArrayList<String>();
    }

    public List<Candidate> extract(Turn turn) {
        List<Candidate> out = new ArrayList<Candidate>();
        if (turn == null || turn.automatic) return out;

        Candidate correction = correction(turn.latestRequirement);
        if (correction != null) out.add(correction);

        Candidate repair = repairLesson(turn);
        if (repair != null && !duplicate(out, repair)) out.add(repair);

        Candidate delivery = deliveryConvention(turn);
        if (delivery != null && !duplicate(out, delivery) && out.size() < 2) out.add(delivery);
        return out;
    }

    private static Candidate correction(String text) {
        String value = oneLine(text);
        if (value.length() < 6 || value.length() > 320) return null;
        // "记住/以后/每次" is handled by the earlier user-message proposer. This catches
        // explicit corrective feedback that appears after a result was already delivered.
        if (!value.matches("(?is).*(?:格式不对|不要这样|不要再|以后不要|请改成|应该改成|不是.{0,80}而是|纠正).*"))
            return null;
        if (unsafe(value)) return null;
        Candidate candidate = new Candidate();
        candidate.type = "feedback";
        candidate.text = value;
        candidate.evidenceQuote = value;
        candidate.trigger = "user_correction";
        candidate.confidence = 0.92;
        return candidate;
    }

    private static Candidate repairLesson(Turn turn) {
        if (!turn.completed || turn.evidence == null) return null;
        Map<String, Signal> failed = new LinkedHashMap<String, Signal>();
        for (Signal signal : turn.evidence) {
            if (signal == null || signal.tool == null || signal.tool.trim().isEmpty()) continue;
            String tool = signal.tool.trim();
            if (!signal.success) {
                failed.put(tool, signal);
                continue;
            }
            Signal prior = failed.remove(tool);
            if (prior == null) continue;
            String error = clip(oneLine(prior.result), 180);
            String success = clip(oneLine(signal.result), 180);
            if (unsafe(error) || unsafe(success)) continue;
            Candidate candidate = new Candidate();
            candidate.type = "feedback";
            candidate.text = "在项目中使用 " + tool + " 时，先检查失败回执与前置条件；本项目曾出现失败后修正并成功的情况。";
            candidate.evidenceQuote = "失败: " + error + (success.isEmpty() ? "" : "；后续成功: " + success);
            candidate.trigger = "failure_then_success";
            candidate.confidence = 0.81;
            return candidate;
        }
        return null;
    }

    private static Candidate deliveryConvention(Turn turn) {
        if (!turn.completed || turn.rounds < 4 || turn.artifacts == null || turn.artifacts.isEmpty())
            return null;
        String goal = clip(oneLine(turn.objective), 120);
        if (goal.isEmpty() || unsafe(goal)) return null;
        List<String> names = new ArrayList<String>();
        for (String artifact : turn.artifacts) {
            if (artifact == null || artifact.trim().isEmpty()) continue;
            String name;
            try { name = Paths.get(artifact).getFileName().toString(); }
            catch (RuntimeException invalid) { name = artifact; }
            name = clip(name, 80);
            if (!name.isEmpty() && !names.contains(name)) names.add(name);
            if (names.size() >= 4) break;
        }
        if (names.isEmpty()) return null;
        Candidate candidate = new Candidate();
        candidate.type = "project";
        candidate.text = "本项目长任务「" + goal + "」需要先完成中间核验再交付；已验证成果类型包括 "
                + String.join("、", names) + "。";
        candidate.evidenceQuote = "轮次 " + turn.rounds + "；成果 " + String.join("、", names);
        candidate.trigger = "long_task_delivery";
        candidate.confidence = 0.78;
        return candidate;
    }

    private static boolean duplicate(List<Candidate> candidates, Candidate candidate) {
        for (Candidate existing : candidates)
            if (existing != null && candidate.text != null && candidate.text.equals(existing.text)) return true;
        return false;
    }

    private static boolean unsafe(String text) {
        if (text == null || text.length() > 1200) return true;
        String lower = text.toLowerCase(Locale.ROOT);
        return lower.matches("(?s).*(?:密码|口令|密钥|私钥|令牌|api[_ -]?key|secret|sk-[a-z0-9]{8,}|bearer\\s+[a-z0-9._-]+|jdbc:[^\\s]+@).*" );
    }

    private static String oneLine(String value) {
        return value == null ? "" : value.replace('\r', ' ').replace('\n', ' ').replaceAll("\\s+", " ").trim();
    }

    private static String clip(String value, int max) {
        if (value == null) return "";
        return value.length() <= max ? value : value.substring(0, max) + "...";
    }
}
