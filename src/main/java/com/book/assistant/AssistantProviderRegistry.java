package com.book.assistant;

import static com.book.assistant.AssistantModels.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.stereotype.Component;

@Component
public class AssistantProviderRegistry {
    private final Map<String,AssistantProviderAdapter> adapters;
    public AssistantProviderRegistry(List<AssistantProviderAdapter> providers) {
        var registered = new HashMap<String,AssistantProviderAdapter>();
        for (var provider : providers) if (registered.putIfAbsent(provider.key(), provider) != null) throw new IllegalStateException("Duplicate assistant adapter key.");
        this.adapters = Map.copyOf(registered);
    }
    public AssistantProviderAdapter adapter(ModelConfig model) {
        validateConfiguration(model);
        var adapter = adapters.get(model.adapterKey());
        if (adapter == null) throw AssistantSchema.invalid("The configured provider adapter is not registered.");
        adapter.validate(model); return adapter;
    }
    public void verified(ModelConfig model) {
        adapter(model);
        if (!model.enabled() || !Boolean.TRUE.equals(model.capabilities().get("verified")) || !fingerprint(model).equals(model.capabilities().get("settingsFingerprint")))
            throw AssistantRepository.conflict("The assistant model settings have not passed adapter verification.");
    }
    public void validateConfiguration(ModelConfig model) {
        if (model.provider() == null || !model.provider().matches("[A-Za-z][A-Za-z0-9_-]{0,39}") || model.adapterKey() == null || !model.adapterKey().matches("[a-z][a-zA-Z0-9._-]{0,63}")
                || model.modelName() == null || model.modelName().isBlank() || model.modelName().length() > 255) throw AssistantSchema.invalid("A provider, registered adapter and model name are required.");
        URI endpoint;
        try { endpoint = URI.create(model.baseUrl()); } catch (RuntimeException invalid) { throw AssistantSchema.invalid("A valid provider endpoint is required."); }
        if (model.baseUrl().length() > 2048 || !Set.of("http", "https").contains(endpoint.getScheme()) || endpoint.getHost() == null
                || endpoint.getUserInfo() != null || endpoint.getRawQuery() != null || endpoint.getRawFragment() != null)
            throw AssistantSchema.invalid("Provider endpoints must be HTTP(S) URLs without credentials, query or fragment.");
        if (model.secretRef() != null && !model.secretRef().matches("(?:env:ASSISTANT_SECRET_[A-Z0-9_]{1,180}|assistant\\.secrets\\.[A-Za-z0-9._-]{1,180})")) throw AssistantSchema.invalid("Use a configured assistant secret reference, never a credential value.");
        rejectSecrets(model.options()); rejectSecrets(model.capabilities());
        if (model.toolMode() == null || !Set.of("NATIVE_TOOLS", "STRUCTURED_JSON").contains(model.toolMode())) throw AssistantSchema.invalid("Unsupported provider tool mode.");
    }
    public static void rejectSecrets(Object value) {
        if (value instanceof Map<?,?> map) for (var entry : map.entrySet()) {
            String key = entry.getKey().toString().replaceAll("[^A-Za-z0-9]", "").toLowerCase(Locale.ROOT);
            if (key.contains("password") || key.contains("secret") || key.contains("credential") || key.contains("apikey") || key.contains("authorization") || key.equals("token") || key.endsWith("token"))
                throw AssistantSchema.invalid("Credentials belong in the configured secret mechanism, not options or capabilities.");
            rejectSecrets(entry.getValue());
        } else if (value instanceof Collection<?> collection) collection.forEach(AssistantProviderRegistry::rejectSecrets);
    }
    public static String fingerprint(ModelConfig model) {
        try {
            var settings = new TreeMap<String,Object>(); settings.put("provider", model.provider()); settings.put("adapter", model.adapterKey()); settings.put("model", model.modelName());
            settings.put("endpoint", model.baseUrl()); settings.put("secretRef", model.secretRef()); settings.put("mode", model.toolMode()); settings.put("options", sorted(model.options()));
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(AssistantJson.write(settings).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static Object sorted(Object value) {
        if (value instanceof Map<?,?> map) { var result = new TreeMap<String,Object>(); map.forEach((key,item)->result.put(key.toString(), sorted(item))); return result; }
        if (value instanceof Collection<?> items) return items.stream().map(AssistantProviderRegistry::sorted).toList();
        return value;
    }
}
