package com.book.assistant;

import java.util.*;
import java.util.regex.Pattern;

/** A conservative requested-scope fence, never a substitute for provider action selection. */
final class AssistantScope {
    private final Set<String> requested;
    private final boolean searchOnly;
    private AssistantScope(Set<String> requested, boolean searchOnly) { this.requested = requested; this.searchOnly = searchOnly; }
    static AssistantScope of(AssistantModels.Run run) {
        String input = run.userRequest() + " " + Objects.toString(run.uiContext().get("clarification"), "");
        var actions = new HashSet<String>();
        boolean searchLead = Pattern.compile("(?iu)^\\s*(?:please\\s+)?(?:find|search)\\b").matcher(input).find();
        boolean anotherView = Pattern.compile("(?iu)\\b(?:and|then|also)\\s+(?:please\\s+)?(?:open|view|read|display|show)\\b").matcher(input).find();
        // A format or a verb in a searched title does not itself request navigation.
        if (searchLead && !anotherView) return new AssistantScope(Set.of(), true);
        boolean details = Pattern.compile("(?iu)\\b(?:show|open|view|display)\\s+(?:(?:me|the|this|selected|book)\\s+)*details\\b|\\bbook\\s+details\\b").matcher(input).find();
        boolean bookView = contains(input, "open|view|display|read|reading|show")
                && (contains(input, "book") || run.uiContext().containsKey("selectedBookId") && contains(input, "this|selected|current|it"));
        boolean pdf = !details && (contains(input, "pdf") || Pattern.compile("(?iu)^\\s*(?:please\\s+)?read\\b").matcher(input).find());
        if (pdf) actions.add("VIEW_PDF");
        // A title containing Home or Topics is data, not another requested operation.
        String topicClause = pdf
                ? "(?:\\b(?:and|also|then)\\b|[;,])\\s*(?:please\\s+)?(?:show|open|view|display|list)\\s+(?:(?:the|its|book)\\s+)*topics?\\b|^\\s*(?:please\\s+)?(?:show|list)\\s+(?:the\\s+)?topics?\\s+(?:and|then)\\b"
                : "\\b(?:show|list|open|view|display)\\s+(?:(?:me|the|its|book)\\s+)*topics?(?=\\s*(?:$|[.!?]|of\\b|for\\b|from\\b|and\\b|then\\b))|\\btable of contents\\b";
        if (Pattern.compile("(?iu)" + topicClause + "|\\bbook\\s+topics?\\s*[.!?]?\\s*$").matcher(input).find()) actions.add("SHOW_TOPICS");
        String homeClause = "(?:^|(?:\\band\\b|\\bthen\\b|[;,])\\s*)(?:please\\s+)?(?:go|navigate|return|take me|open|show|display)\\s+(?:(?:back|to)\\s+)*(?:the\\s+)?home(?:\\s*page)?(?=\\s*(?:[.!?]|$|\\band\\b|\\bthen\\b|[,;]))";
        if (Pattern.compile("(?iu)" + homeClause).matcher(input.strip()).find()) actions.add("OPEN_HOME");
        if (actions.isEmpty()) {
            if (details) actions.add("OPEN_BOOK");
            else if (bookView) actions.add("VIEW_PDF");
        }
        boolean search = actions.isEmpty() && (contains(input, "find|search|list") || contains(input, "books")) && !contains(input, "open|view|read|display");
        return new AssistantScope(Set.copyOf(actions), search);
    }
    private static boolean contains(String text, String alternatives) { return Pattern.compile("(?iu)\\b(?:" + alternatives + ")\\b").matcher(text).find(); }
    void check(AssistantModels.Action action) {
        if (!"FRONTEND".equals(action.executor())) {
            if (requested.equals(Set.of("OPEN_HOME"))) throw AssistantRepository.conflict("A Home-only request does not require a book search; the extra action was not executed.");
            return;
        }
        if (searchOnly || !requested.isEmpty() && !requested.contains(action.actionKey())) throw AssistantRepository.conflict("The provider selected a view outside the requested scope; it was not opened.");
    }
    boolean completedByFrontend(List<AssistantModels.Step> steps) {
        var completed = new HashSet<String>();
        for (var step : steps) if ("FRONTEND".equals(step.executor()) && "SUCCEEDED".equals(step.status())) completed.add(step.actionKey());
        return requested.isEmpty() ? !completed.isEmpty() : completed.containsAll(requested);
    }
    boolean requiredViewsComplete(List<AssistantModels.Step> steps) {
        return requested.isEmpty() || completedByFrontend(steps);
    }
    Set<String> requiredActions() { return requested; }
}
