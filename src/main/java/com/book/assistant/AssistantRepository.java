package com.book.assistant;

import static com.book.assistant.AssistantJson.*;
import static com.book.assistant.AssistantModels.*;
import java.util.*;
import com.book.time.UtcDates;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/** Only inputs, state and fixed completion labels are written. No response/output column exists. */
@Repository
public class AssistantRepository {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final String json;
    public AssistantRepository(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = jdbc; this.tx = new TransactionTemplate(manager);
        this.json = Boolean.TRUE.equals(jdbc.execute((java.sql.Connection connection) -> connection.getMetaData().getDatabaseProductName().equals("H2"))) ? "? FORMAT JSON" : "?";
    }
    public List<ModelConfig> models() { return jdbc.queryForList("SELECT * FROM ai_model_config ORDER BY id").stream().map(this::model).toList(); }
    public ModelConfig model(String key) {
        var rows = jdbc.queryForList("SELECT * FROM ai_model_config WHERE config_key=?", key);
        if (rows.size() != 1) throw missing(); return model(rows.getFirst());
    }
    public ModelConfig configured() {
        var rows = jdbc.queryForList("SELECT * FROM ai_model_config WHERE enabled=TRUE ORDER BY CASE WHEN config_key='default' THEN 0 ELSE 1 END,id");
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "A Super Admin must configure and verify an assistant model first.");
        return model(rows.getFirst());
    }
    public ModelConfig saveModel(String key, ModelInput input, boolean enabled, Map<String,Object> capabilities) {
        tx.executeWithoutResult(status -> {
            var found = jdbc.queryForList("SELECT id FROM ai_model_config WHERE config_key=? FOR UPDATE", key);
            if (found.isEmpty()) jdbc.update("INSERT INTO ai_model_config(config_key,provider,adapter_key,model_name,base_url,secret_ref,tool_mode,capabilities,options,enabled) VALUES(?,?,?,?,?,?,?," + json + "," + json + ",?)",
                    key, input.provider(), input.adapterKey(), input.modelName(), input.baseUrl(), input.secretRef(), input.toolMode(), write(capabilities), write(input.options() == null ? Map.of() : input.options()), enabled);
            else jdbc.update("UPDATE ai_model_config SET provider=?,adapter_key=?,model_name=?,base_url=?,secret_ref=?,tool_mode=?,capabilities=" + json + ",options=" + json + ",enabled=?,updated_at=? WHERE config_key=?",
                    input.provider(), input.adapterKey(), input.modelName(), input.baseUrl(), input.secretRef(), input.toolMode(), write(capabilities), write(input.options() == null ? Map.of() : input.options()), enabled, UtcDates.now(), key);
        });
        return model(key);
    }
    public ModelConfig verified(ModelConfig tested, Map<String,Object> capabilities, boolean enabled) {
        tx.executeWithoutResult(status -> {
            var rows = jdbc.queryForList("SELECT * FROM ai_model_config WHERE id=? FOR UPDATE", tested.id());
            if (rows.size() != 1 || !AssistantProviderRegistry.fingerprint(model(rows.getFirst())).equals(AssistantProviderRegistry.fingerprint(tested))) throw conflict("Model settings changed during verification; verify the current settings again.");
            jdbc.update("UPDATE ai_model_config SET capabilities=" + json + ",enabled=?,updated_at=? WHERE id=?", write(capabilities), enabled, UtcDates.now(), tested.id());
        });
        return model(tested.configKey());
    }
    public List<Action> actions() { return jdbc.queryForList("SELECT * FROM assistant_action ORDER BY action_key,version").stream().map(this::action).toList(); }
    public Action action(String key, int version) {
        var rows = jdbc.queryForList("SELECT * FROM assistant_action WHERE action_key=? AND version=?", key, version);
        if (rows.size() != 1) throw conflict("The model selected an unregistered action version."); return action(rows.getFirst());
    }
    public Action saveAction(String key, int version, ActionInput input) {
        tx.executeWithoutResult(status -> {
            var rows = jdbc.queryForList("SELECT * FROM assistant_action WHERE action_key=? AND version=? FOR UPDATE", key, version);
            Action replacement = new Action(key, version, input.description(), input.inputSchema(), input.executor(), input.handlerKey(), input.permissionKey(), Boolean.TRUE.equals(input.enabled()));
            if (!rows.isEmpty()) {
                Action previous = action(rows.getFirst());
                boolean unchanged = sameContract(previous, replacement);
                if (!unchanged) throw conflict("A registered action version is immutable; register a new implemented version.");
                jdbc.update("UPDATE assistant_action SET enabled=?,updated_at=? WHERE action_key=? AND version=?", replacement.enabled(), UtcDates.now(), key, version);
            } else jdbc.update("INSERT INTO assistant_action(action_key,version,description,input_schema,executor,handler_key,permission_key,enabled) VALUES(?,?,?," + json + ",?,?,?,?)",
                    key, version, input.description(), write(input.inputSchema()), input.executor(), input.handlerKey(), input.permissionKey(), replacement.enabled());
        });
        return action(key, version);
    }
    private boolean sameContract(Action a, Action b) {
        return Objects.equals(a.description(), b.description()) && Objects.equals(a.inputSchema(), b.inputSchema()) && Objects.equals(a.executor(), b.executor())
                && Objects.equals(a.handlerKey(), b.handlerKey()) && Objects.equals(a.permissionKey(), b.permissionKey());
    }
    public Creation reserve(long user, long tenant, String key, String request, Map<String,Object> context, ModelConfig model) {
        try {
            return tx.execute(status -> {
                var found = jdbc.queryForList("SELECT * FROM assistant_run WHERE request_key=?", key);
                if (!found.isEmpty()) return new Creation(existing(found.getFirst(), user, tenant, request, context), false);
                Map<String,Object> snapshot = new LinkedHashMap<>();
                snapshot.put("provider", model.provider()); snapshot.put("adapterKey", model.adapterKey()); snapshot.put("modelName", model.modelName());
                snapshot.put("baseUrl", model.baseUrl()); snapshot.put("toolMode", model.toolMode()); snapshot.put("options", model.options());
                long id = insert("INSERT INTO assistant_run(request_key,user_id,tenant_id,model_config_id,model_snapshot,user_request,ui_context,status) VALUES(?,?,?,?," + json + ",?," + json + ",'PENDING')",
                        key, user, tenant, model.id(), write(snapshot), request, write(context));
                return new Creation(run(id, user, tenant), true);
            });
        } catch (DuplicateKeyException race) {
            var rows = jdbc.queryForList("SELECT * FROM assistant_run WHERE request_key=?", key);
            if (rows.size() != 1) throw race; return new Creation(existing(rows.getFirst(), user, tenant, request, context), false);
        }
    }
    public Optional<Run> existing(long user, long tenant, String key, String request, Map<String,Object> context) {
        var rows = jdbc.queryForList("SELECT * FROM assistant_run WHERE request_key=?", key);
        return rows.isEmpty() ? Optional.empty() : Optional.of(existing(rows.getFirst(), user, tenant, request, context));
    }
    private Run existing(Map<String,Object> row, long user, long tenant, String request, Map<String,Object> context) {
        Run run = run(row);
        if (run.userId() != user || run.tenantId() != tenant) throw missing();
        if (!run.userRequest().equals(request) || !write(new TreeMap<>(initialContext(run.uiContext()))).equals(write(new TreeMap<>(initialContext(context))))) throw conflict("This request UUID was already used for different input.");
        return run;
    }
    private Map<String,Object> initialContext(Map<String,Object> context) {
        var result = new LinkedHashMap<>(context); result.remove("clarification"); result.remove("resolvedBookId"); return result;
    }
    public Run run(long id, long user, long tenant) {
        var rows = jdbc.queryForList("SELECT * FROM assistant_run WHERE id=? AND user_id=? AND tenant_id=?", id, user, tenant);
        if (rows.size() != 1) throw missing(); return run(rows.getFirst());
    }
    private Run locked(Run expected) {
        var rows = jdbc.queryForList("SELECT * FROM assistant_run WHERE id=? AND user_id=? AND tenant_id=? FOR UPDATE", expected.id(), expected.userId(), expected.tenantId());
        if (rows.size() != 1) throw missing(); return run(rows.getFirst());
    }
    public Run start(Run expected) {
        return tx.execute(status -> {
            Run run = locked(expected); if (!"PENDING".equals(run.status())) throw conflict("This run has already started.");
            jdbc.update("UPDATE assistant_run SET status='RUNNING',started_at=?,updated_at=? WHERE id=?", UtcDates.now(), UtcDates.now(), run.id());
            return run(run.id(), run.userId(), run.tenantId());
        });
    }
    public Run resume(Run expected, Map<String,Object> context) {
        return tx.execute(status -> {
            Run run = locked(expected); if (!"WAITING_USER".equals(run.status())) throw conflict("This run is not waiting for input.");
            jdbc.update("UPDATE assistant_run SET status='RUNNING',ui_context=" + json + ",updated_at=? WHERE id=?", write(context), UtcDates.now(), run.id());
            return run(run.id(), run.userId(), run.tenantId());
        });
    }
    public void state(Run expected, String state) {
        if (!Set.of("WAITING_USER", "SUCCEEDED", "FAILED", "CANCELLED").contains(state)) throw new IllegalArgumentException("Invalid run transition target.");
        tx.executeWithoutResult(status -> {
            Run run = locked(expected); if (terminal(run.status())) return;
            if ("SUCCEEDED".equals(state) && jdbc.queryForObject("SELECT COUNT(*) FROM assistant_step WHERE run_id=? AND status<>'SUCCEEDED'", Long.class, run.id()) > 0) throw conflict("An action has not completed.");
            if (terminal(state)) {
                jdbc.update("UPDATE assistant_run SET status=?,finished_at=?,updated_at=? WHERE id=?", state, UtcDates.now(), UtcDates.now(), run.id());
                if (!"SUCCEEDED".equals(state)) jdbc.update("UPDATE assistant_step SET status='CANCELLED',finished_at=?,updated_at=? WHERE run_id=? AND status IN ('PENDING','DISPATCHED','RUNNING')", UtcDates.now(), UtcDates.now(), run.id());
            } else jdbc.update("UPDATE assistant_run SET status=?,updated_at=? WHERE id=?", state, UtcDates.now(), run.id());
        });
    }
    public Step plan(Run expected, Action action, Call call) {
        return tx.execute(status -> {
            Run run = locked(expected); if (!"RUNNING".equals(run.status())) throw conflict("This run is no longer executing.");
            currentLockedAction(action);
            if (jdbc.queryForObject("SELECT COUNT(*) FROM assistant_step WHERE run_id=? AND status IN ('PENDING','DISPATCHED','RUNNING')", Long.class, run.id()) > 0) throw conflict("Another action is still active.");
            int order = jdbc.queryForObject("SELECT COALESCE(MAX(step_no),0)+1 FROM assistant_step WHERE run_id=?", Integer.class, run.id());
            String state = "FRONTEND".equals(action.executor()) ? "DISPATCHED" : "RUNNING";
            long id = insert("INSERT INTO assistant_step(run_id,step_no,action_key,action_version,arguments,provider_call_id,status,started_at) VALUES(?,?,?,?," + json + ",?,?,?)",
                    run.id(), order, action.actionKey(), action.version(), write(call.arguments()), call.providerCallId(), state, "RUNNING".equals(state) ? UtcDates.now() : null);
            return step(run, id);
        });
    }
    public List<Step> steps(Run run) {
        return jdbc.queryForList("SELECT s.*,a.executor FROM assistant_step s JOIN assistant_action a ON a.action_key=s.action_key AND a.version=s.action_version WHERE s.run_id=? ORDER BY s.step_no", run.id()).stream().map(this::step).toList();
    }
    public Step step(Run run, long id) {
        return steps(run).stream().filter(step -> step.id() == id).findFirst().orElseThrow(AssistantRepository::missing);
    }
    private Step lockedStep(Run run, long id) {
        var rows = jdbc.queryForList("SELECT s.*,a.executor FROM assistant_step s JOIN assistant_action a ON a.action_key=s.action_key AND a.version=s.action_version WHERE s.run_id=? AND s.id=? FOR UPDATE", run.id(), id);
        if (rows.size() != 1) throw missing(); return step(rows.getFirst());
    }
    private void identity(Step step, String action, int version) {
        if (!step.actionKey().equals(action) || step.actionVersion() != version || !"FRONTEND".equals(step.executor())) throw conflict("The action acknowledgment does not match this step.");
    }
    public Step claim(Run expected, long id, StepIdentity identity, Action selected, java.util.function.Consumer<Action> authorization) {
        return tx.execute(status -> {
            Run run = locked(expected); Step step = lockedStep(run, id); identity(step, identity.actionKey(), identity.actionVersion());
            if (!"RUNNING".equals(run.status()) || !"DISPATCHED".equals(step.status())) throw conflict("This frontend action was already claimed or is no longer available. It will not be dispatched twice.");
            Action current = currentLockedAction(selected); authorization.accept(current);
            jdbc.update("UPDATE assistant_step SET status='RUNNING',started_at=?,updated_at=? WHERE id=?", UtcDates.now(), UtcDates.now(), id);
            return step(run, id);
        });
    }
    public boolean acknowledge(Run expected, long id, Acknowledgment acknowledgment, String label, Action selected, java.util.function.Consumer<Action> authorization) {
        if (acknowledgment.status() == null || !Set.of("SUCCEEDED", "FAILED").contains(acknowledgment.status())) throw AssistantSchema.invalid("Acknowledgment status must be SUCCEEDED or FAILED.");
        return tx.execute(status -> {
            Run run = locked(expected); Step step = lockedStep(run, id); identity(step, acknowledgment.actionKey(), acknowledgment.actionVersion());
            Action current = currentLockedAction(selected); authorization.accept(current);
            return finish(run, step, acknowledgment.status(), label);
        });
    }
    public boolean completeBackend(Run expected, long id, boolean success, String label) {
        return tx.execute(status -> {
            Run run = locked(expected); Step step = lockedStep(run, id);
            if (!"BACKEND".equals(step.executor())) throw conflict("Not a backend action.");
            return finish(run, step, success ? "SUCCEEDED" : "FAILED", label);
        });
    }
    public <T> T executeBackend(Run expected, long id, Action selected, java.util.function.Function<Action,T> execution, String label) {
        return tx.execute(status -> {
            Run run = locked(expected); Step step = lockedStep(run, id);
            if (!"BACKEND".equals(step.executor()) || !"RUNNING".equals(run.status()) || !"RUNNING".equals(step.status())) throw conflict("This backend action is no longer executing.");
            Action current = currentLockedAction(selected);
            T transientOutput = execution.apply(current);
            finish(run, step, "SUCCEEDED", label);
            return transientOutput;
        });
    }
    private Action currentLockedAction(Action selected) {
        var rows = jdbc.queryForList("SELECT * FROM assistant_action WHERE action_key=? AND version=? FOR UPDATE", selected.actionKey(), selected.version());
        if (rows.size() != 1) throw conflict("This action version is no longer registered.");
        Action current = action(rows.getFirst());
        if (!current.enabled() || !sameContract(current, selected)) throw conflict("The action was disabled or its unused contract changed before dispatch. It was not executed.");
        return current;
    }
    private boolean finish(Run run, Step step, String state, String label) {
        if (step.status().equals(state)) return false;
        if (!"RUNNING".equals(run.status()) || !"RUNNING".equals(step.status())) throw conflict("This action is not executing; late completion was rejected.");
        jdbc.update("UPDATE assistant_step SET status=?,finished_at=?,updated_at=? WHERE id=?", state, UtcDates.now(), UtcDates.now(), step.id());
        if ("SUCCEEDED".equals(state)) {
            int order = jdbc.queryForObject("SELECT COALESCE(MAX(action_order),0)+1 FROM assistant_history WHERE run_id=?", Integer.class, run.id());
            jdbc.update("INSERT INTO assistant_history(run_id,step_id,action_order,action_label,action_input) VALUES(?,?,?,?," + json + ")",
                    run.id(), step.id(), order, label, step.arguments().isEmpty() ? null : write(step.arguments()));
        } else jdbc.update("UPDATE assistant_run SET status='FAILED',finished_at=?,updated_at=? WHERE id=?", UtcDates.now(), UtcDates.now(), run.id());
        return true;
    }
    public List<History> history(Run run) {
        return jdbc.queryForList("SELECT step_id,action_order,action_label,action_input FROM assistant_history WHERE run_id=? ORDER BY action_order", run.id()).stream()
                .map(row -> new History(number(row, "step_id"), ((Number) row.get("action_order")).intValue(), row.get("action_label").toString(), row.get("action_input") == null ? null : object(row.get("action_input")))).toList();
    }
    private long insert(String sql, Object... arguments) {
        var holder = new GeneratedKeyHolder();
        jdbc.update(connection -> { var statement = connection.prepareStatement(sql, new String[]{"id"}); for (int i = 0; i < arguments.length; i++) statement.setObject(i + 1, arguments[i]); return statement; }, holder);
        Number key = holder.getKey(); if (key == null) throw new IllegalStateException("Assistant identifier was not generated."); return key.longValue();
    }
    private ModelConfig model(Map<String,Object> row) { return new ModelConfig(number(row,"id"), row.get("config_key").toString(), row.get("provider").toString(), row.get("adapter_key").toString(), row.get("model_name").toString(), row.get("base_url").toString(), Objects.toString(row.get("secret_ref"), null), row.get("tool_mode").toString(), object(row.get("capabilities")), object(row.get("options")), Boolean.TRUE.equals(row.get("enabled")) || Integer.valueOf(1).equals(row.get("enabled"))); }
    private Action action(Map<String,Object> row) { return new Action(row.get("action_key").toString(), ((Number)row.get("version")).intValue(), row.get("description").toString(), object(row.get("input_schema")), row.get("executor").toString(), row.get("handler_key").toString(), Objects.toString(row.get("permission_key"), null), Boolean.TRUE.equals(row.get("enabled")) || Integer.valueOf(1).equals(row.get("enabled"))); }
    private Run run(Map<String,Object> row) { return new Run(number(row,"id"), row.get("request_key").toString(), number(row,"user_id"), number(row,"tenant_id"), number(row,"model_config_id"), object(row.get("model_snapshot")), row.get("user_request").toString(), object(row.get("ui_context")), row.get("status").toString()); }
    private Step step(Map<String,Object> row) { return new Step(number(row,"id"), number(row,"run_id"), ((Number)row.get("step_no")).intValue(), row.get("action_key").toString(), ((Number)row.get("action_version")).intValue(), row.get("executor").toString(), object(row.get("arguments")), Objects.toString(row.get("provider_call_id"), null), row.get("status").toString()); }
    public static boolean terminal(String status) { return Set.of("SUCCEEDED", "FAILED", "CANCELLED").contains(status); }
    static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
    static ResponseStatusException missing() { return new ResponseStatusException(HttpStatus.NOT_FOUND, "The assistant record is unavailable for this user and workspace."); }
}
