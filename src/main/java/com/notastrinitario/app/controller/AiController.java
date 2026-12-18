package com.notastrinitario.app.controller;

import com.notastrinitario.app.config.AppProperties;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import jakarta.annotation.PostConstruct;

/**
 * Proxy hacia proveedores de IA compatibles con el formato OpenAI
 * (chat/completions) para generar planes de estudio. Usa, en este orden, todas
 * las API keys de Gemini configuradas (GEMINI_API_KEYS=key1,key2,...) y, como
 * ultimo respaldo, la de Mistral (MISTRAL_API_KEY). Si una key falla (invalida,
 * sin cuota, 429, 5xx, timeout...) se prueba automaticamente la siguiente.
 * Las keys viven SOLO en el backend, de modo que el frontend nunca las ve.
 *
 *  - POST /api/ai/study-plan-stream       → reenvía el stream SSE de Mistral
 *    (formato OpenAI: choices[0].delta.content) tal cual al frontend.
 *  - POST /api/ai/study-plan-continuation → petición NO streaming; devuelve
 *    JSON {"content": "..."} con la continuación del plan.
 */
@RestController
@RequestMapping("/api/ai")
public class AiController {

    private static final Logger log = LoggerFactory.getLogger(AiController.class);

    private final AppProperties appProperties;

    public AiController(AppProperties appProperties) {
        this.appProperties = appProperties;
    }

    /** Un proveedor concreto = endpoint + modelo + una API key. */
    private record Provider(String name, String url, String model, String key) {}

    /** Agrega al set las keys de un texto separado por comas/espacios/;. */
    private static void addKeys(Set<String> target, String raw) {
        if (raw == null || raw.isBlank()) return;
        for (String k : raw.split("[,;\\s]+")) {
            String t = k.trim();
            if (!t.isEmpty()) target.add(t);
        }
    }

    /**
     * Lista ordenada de proveedores a intentar: primero cada key de Gemini
     * (GEMINI_API_KEYS / GEMINI_API_KEY / app.ai.gemini-api-keys), despues
     * Mistral si tiene key. Se lee en cada peticion, asi que basta con
     * reiniciar el backend tras cambiar el .env.
     */
    private List<Provider> providers() {
        AppProperties.Ai ai = appProperties.getAi();
        List<Provider> list = new ArrayList<>();

        Set<String> geminiKeys = new LinkedHashSet<>();
        addKeys(geminiKeys, System.getenv("GEMINI_API_KEYS"));
        addKeys(geminiKeys, System.getenv("GEMINI_API_KEY"));
        if (ai != null) addKeys(geminiKeys, ai.getGeminiApiKeys());

        String gUrl = ai != null && ai.getGeminiUrl() != null && !ai.getGeminiUrl().isBlank()
                ? ai.getGeminiUrl()
                : "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions";
        String gModel = ai != null && ai.getGeminiModel() != null && !ai.getGeminiModel().isBlank()
                ? ai.getGeminiModel() : "gemini-3.1-flash-lite";
        int n = 1;
        for (String k : geminiKeys) {
            list.add(new Provider("Gemini #" + n++, gUrl, gModel, k));
        }

        String mKey = apiKeyOrNull();
        if (mKey != null && !mKey.isBlank()) {
            list.add(new Provider("Mistral", url(), model(), mKey.trim()));
        }
        return list;
    }

    /** Se ejecuta UNA vez al arrancar y deja claro en los logs que keys hay. */
    @PostConstruct
    public void checkAiConfigOnStartup() {
        List<Provider> list = providers();
        if (list.isEmpty()) {
            log.warn("========================================================================");
            log.warn(" [IA] NO hay ninguna API key configurada (Gemini ni Mistral).");
            log.warn(" [IA] La generacion de planes de estudio con IA NO va a funcionar.");
            log.warn(" [IA] Define GEMINI_API_KEYS=key1,key2 en el archivo .env (o MISTRAL_API_KEY).");
            log.warn("========================================================================");
        } else {
            StringBuilder sb = new StringBuilder();
            for (Provider p : list) {
                if (sb.length() > 0) sb.append(" -> ");
                sb.append(p.name()).append(" (").append(p.model()).append(')');
            }
            log.info("[IA] Orden de proveedores/keys: {}", sb);
        }
    }

    /** Key de Mistral sin lanzar excepcion: env MISTRAL_API_KEY o app.ai.mistral-api-key. */
    private String apiKeyOrNull() {
        String envKey = System.getenv("MISTRAL_API_KEY");
        if (envKey != null && !envKey.isBlank()) {
            return envKey;
        }
        return appProperties.getAi() != null ? appProperties.getAi().getMistralApiKey() : null;
    }

    private String model() {
        return appProperties.getAi() != null && appProperties.getAi().getMistralModel() != null
                && !appProperties.getAi().getMistralModel().isBlank()
                ? appProperties.getAi().getMistralModel()
                : "mistral-large-2512";
    }

    private String url() {
        return appProperties.getAi() != null && appProperties.getAi().getMistralUrl() != null
                && !appProperties.getAi().getMistralUrl().isBlank()
                ? appProperties.getAi().getMistralUrl()
                : "https://api.mistral.ai/v1/chat/completions";
    }

    /** Mensaje corto para el usuario segun el codigo HTTP del proveedor. */
    private String userMessageForStatus(int status) {
        if (status == 429) return "Límite de solicitudes alcanzado. Espera unos minutos e intenta de nuevo.";
        if (status == 401 || status == 403) return "Todas las API keys de IA fallaron o son inválidas. Contacta al administrador.";
        if (status == 503) return "Servicio de IA no disponible temporalmente. Intenta más tarde.";
        return "Error del servicio de IA (HTTP " + status + "). Intenta de nuevo.";
    }

    private static String shorten(String s) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() > 300 ? t.substring(0, 300) + "..." : t;
    }

    /** Escapa un texto como literal JSON (string). */
    private String jsonStr(String s) {
        if (s == null) s = "";
        StringBuilder sb = new StringBuilder();
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20) {
                        char bs = '\\';
                        sb.append(bs).append('u').append(String.format("%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    /** Lee un literal JSON string que empieza en start (tras la comilla de
     *  apertura) respetando escapes, y devuelve su valor. */
    private String readJsonString(String s, int start) {
        StringBuilder sb = new StringBuilder();
        int i = start;
        while (i < s.length()) {
            char ch = s.charAt(i);
            if (ch == '\\') {
                if (i + 1 >= s.length()) break;
                char nxt = s.charAt(i + 1);
                switch (nxt) {
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case '/' -> sb.append('/');
                    case 'n' -> sb.append('\n');
                    case 't' -> sb.append('\t');
                    case 'r' -> sb.append('\r');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'u' -> {
                        if (i + 6 <= s.length()) {
                            try {
                                sb.append((char) Integer.parseInt(s.substring(i + 2, i + 6), 16));
                                i += 4;
                            } catch (NumberFormatException e) {
                                sb.append(nxt);
                            }
                        }
                    }
                    default -> sb.append(nxt);
                }
                i += 2;
            } else if (ch == '"') {
                break;
            } else {
                sb.append(ch);
                i++;
            }
        }
        return sb.toString();
    }

    /** Extrae message.content de una respuesta OpenAI/Mistral NO streaming. */
    private String extractMessageContent(String json) {
        if (json == null || json.isEmpty()) return "";
        int msgIdx = json.indexOf("\"message\":");
        if (msgIdx < 0) return "";
        int contentIdx = json.indexOf("\"content\"", msgIdx);
        if (contentIdx < 0) return "";
        int colon = json.indexOf(':', contentIdx);
        if (colon < 0) return "";
        int start = json.indexOf('"', colon);
        if (start < 0) return "";
        return readJsonString(json, start + 1);
    }

    /** Cuerpo OpenAI-compatible con los mensajes ya serializados (JSON array). */
    private String buildBody(String model, String messagesJson, double temperature, int maxTokens, boolean stream) {
        return "{\"model\":" + jsonStr(model)
                + ",\"messages\":" + messagesJson
                + ",\"temperature\":" + temperature
                + ",\"max_tokens\":" + maxTokens
                + ",\"stream\":" + stream + "}";
    }

    @PostMapping(value = "/study-plan-stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<StreamingResponseBody> generateStudyPlanStream(@RequestBody Map<String, Object> request) {
        final String prompt = request.get("prompt") != null ? request.get("prompt").toString() : "";
        final double temperature = request.get("temperature") != null
                ? Double.parseDouble(request.get("temperature").toString()) : 0.25;
        final int maxTokens = request.get("max_tokens") != null
                ? Integer.parseInt(request.get("max_tokens").toString()) : 12000;

        final String messagesJson = "[{\"role\":\"user\",\"content\":" + jsonStr(prompt) + "}]";

        StreamingResponseBody stream = out -> forwardStream(messagesJson, temperature, maxTokens, out);

        return ResponseEntity.ok()
                // charset explícito: ayuda al navegador a no confundir el
                // chunked encoding con un body "incompleto" por culpa de la
                // decodificación.
                .header("Content-Type", "text/event-stream;charset=UTF-8")
                .header("Cache-Control", "no-cache, no-transform")
                .header("X-Accel-Buffering", "no")
                // Indica al cliente que NO mantenga la conexión abierta
                // tras el último chunk (cierre limpio del chunked encoding).
                .header("Connection", "close")
                .body(stream);
    }

    @PostMapping("/study-plan-continuation")
    public ResponseEntity<Map<String, Object>> generateContinuation(@RequestBody Map<String, Object> request) {
        Map<String, Object> response = new LinkedHashMap<>();
        try {
            final String partialPlan = request.get("partialPlan") != null ? request.get("partialPlan").toString() : "";
            final String followUp = "El plan anterior se cortó antes de finalizar. Continúa estrictamente desde "
                    + "donde se quedó y completa todas las secciones faltantes sin repetir el contenido ya generado. "
                    + "Termina con la frase \"PLAN DE ESTUDIO COMPLETO\".";

            final String messagesJson = "["
                    + "{\"role\":\"system\",\"content\":"
                    + jsonStr("Eres un asistente experto en generar planes de estudio profesionales.") + "},"
                    + "{\"role\":\"user\",\"content\":" + jsonStr(partialPlan) + "},"
                    + "{\"role\":\"user\",\"content\":" + jsonStr(followUp) + "}]";

            String content = postNonStreaming(messagesJson, 0.25, 16000);
            response.put("content", content != null ? content : "");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            response.put("content", "");
            response.put("error", e.getMessage());
            return ResponseEntity.ok(response);
        }
    }

    /** Tiempo máximo (ms) sin recibir NINGÚN dato nuevo de Mistral durante el
     *  streaming. Aumentado a 5 min para planes complejos con max_tokens=8192. */
        private static final int STREAM_READ_TIMEOUT_MS = 300000;

    /** Escribe un evento SSE de error, en el mismo formato que ya sabe leer
     *  el frontend ({"error": "..."}). Nunca lanza excepción. */
    private void writeSseError(OutputStream out, String message) {
        try {
            out.write(("data: {\"error\":" + jsonStr(message) + "}\n\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException ignored) {
            // El cliente ya pudo haber cerrado la conexión; no hay nada más que hacer.
        }
    }

    /** Reenvía el stream SSE (formato OpenAI) al cliente, chunk por chunk de
     *  bytes, probando cada proveedor/API key en orden hasta que uno responda.
     *
     *  - Si un proveedor falla ANTES de enviar datos al cliente (HTTP != 200,
     *    key invalida, cuota agotada, timeout de conexion, stream vacio...)
     *    se pasa al siguiente.
     *  - Si falla A MITAD del stream (ya se enviaron datos) no se puede
     *    reintentar sin duplicar texto: se avisa con un evento de error.
     *  - Siempre se termina con {"error":...} (si todo falló) y "data: [DONE]". */
    @SuppressWarnings("deprecation")
    private void forwardStream(String messagesJson, double temperature, int maxTokens, OutputStream out) throws IOException {
        List<Provider> providers = providers();
        if (providers.isEmpty()) {
            String msg = "No hay ninguna API key de IA configurada. Define GEMINI_API_KEYS en el .env.";
            log.warn("[IA] {}", msg);
            writeSseError(out, msg);
            writeDoneMarker(out);
            return;
        }

        String lastUserMsg = "La IA no devolvió contenido. Por favor intenta generar el plan de nuevo.";
        long totalBytesForwarded = 0;

        try {
            for (int idx = 0; idx < providers.size(); idx++) {
                Provider p = providers.get(idx);
                boolean hasNext = idx < providers.size() - 1;
                HttpURLConnection conn = null;
                try {
                    conn = (HttpURLConnection) new URL(p.url()).openConnection();
                    conn.setRequestMethod("POST");
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json");
                    conn.setRequestProperty("Authorization", "Bearer " + p.key());
                    conn.setRequestProperty("Accept", "text/event-stream");
                    conn.setConnectTimeout(30000);
                    conn.setReadTimeout(STREAM_READ_TIMEOUT_MS);
                    conn.setChunkedStreamingMode(0);

                    String payload = buildBody(p.model(), messagesJson, temperature, maxTokens, true);
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(payload.getBytes(StandardCharsets.UTF_8));
                        os.flush();
                    }

                    int status = conn.getResponseCode();
                    if (status != HttpURLConnection.HTTP_OK) {
                        String body = "";
                        try (InputStream err = conn.getErrorStream()) {
                            body = err != null ? new String(err.readAllBytes(), StandardCharsets.UTF_8) : "";
                        } catch (Exception ignored) {}
                        lastUserMsg = userMessageForStatus(status);
                        log.warn("[IA] {} respondió HTTP {}: {}{}", p.name(), status, shorten(body),
                                hasNext ? " -> probando la siguiente key/proveedor" : "");
                        continue;
                    }

                    byte[] buf = new byte[8192];
                    int read;
                    try (InputStream in = conn.getInputStream()) {
                        while ((read = in.read(buf)) != -1) {
                            if (read > 0) {
                                out.write(buf, 0, read);
                                out.flush();
                                totalBytesForwarded += read;
                            }
                        }
                    }

                    if (totalBytesForwarded > 0) {
                        if (idx > 0) log.info("[IA] Respondió {} tras fallar las anteriores.", p.name());
                        writeDoneMarker(out);
                        return;
                    }
                    lastUserMsg = "La IA no devolvió contenido. Por favor intenta generar el plan de nuevo.";
                    log.warn("[IA] {} cerró el stream sin datos{}", p.name(),
                            hasNext ? " -> probando la siguiente key/proveedor" : "");
                } catch (SocketTimeoutException e) {
                    if (totalBytesForwarded > 0) {
                        log.warn("[IA] Timeout a mitad del stream de {}.", p.name());
                        writeSseError(out, "La IA dejó de responder a mitad del plan. Intenta de nuevo.");
                        writeDoneMarker(out);
                        return;
                    }
                    lastUserMsg = "La IA está tardando demasiado en responder. Por favor intenta de nuevo en unos minutos.";
                    log.warn("[IA] Timeout con {}{}", p.name(), hasNext ? " -> probando la siguiente" : "");
                } catch (IOException e) {
                    if (totalBytesForwarded > 0) {
                        log.warn("[IA] Se cortó el stream de {}: {}", p.name(), e.getMessage());
                        writeSseError(out, "Se interrumpió la conexión con la IA. Intenta de nuevo.");
                        writeDoneMarker(out);
                        return;
                    }
                    lastUserMsg = "No se pudo conectar con el servicio de IA. Intenta de nuevo.";
                    log.warn("[IA] Error de red con {}: {}{}", p.name(), e.getMessage(),
                            hasNext ? " -> probando la siguiente" : "");
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }

            // Ninguna key/proveedor funcionó.
            writeSseError(out, lastUserMsg);
            writeDoneMarker(out);
        } catch (Exception e) {
            log.error("[IA] Error inesperado generando el plan de estudio", e);
            writeSseError(out, "Ocurrió un error inesperado generando el plan. Intenta de nuevo.");
            writeDoneMarker(out);
        } finally {
            try {
                out.flush();
            } catch (IOException ignored) {
                // El cliente ya pudo haber cerrado la conexión.
            }
        }
    }

    /** Escribe el marcador final del stream SSE ("data: [DONE]") y hace
     *  flush. Llamar SIEMPRE antes de salir de forwardStream para que el
     *  navegador cierre el chunked encoding sin error. */
    private void writeDoneMarker(OutputStream out) {
        try {
            out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException ignored) {
            // El cliente ya pudo haber cerrado la conexión.
        }
    }

    /** Petición NO streaming; prueba cada proveedor/API key en orden y
     *  devuelve choices[0].message.content del primero que responda. */
    @SuppressWarnings("deprecation")
    private String postNonStreaming(String messagesJson, double temperature, int maxTokens) throws IOException {
        List<Provider> providers = providers();
        if (providers.isEmpty()) {
            throw new IOException("No hay ninguna API key de IA configurada. Define GEMINI_API_KEYS en el .env.");
        }
        String lastError = "sin respuesta";
        for (int idx = 0; idx < providers.size(); idx++) {
            Provider p = providers.get(idx);
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(p.url()).openConnection();
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("Authorization", "Bearer " + p.key());
                conn.setRequestProperty("Accept", "application/json");
                conn.setConnectTimeout(30000);
                conn.setReadTimeout(120000);

                String payload = buildBody(p.model(), messagesJson, temperature, maxTokens, false);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(payload.getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }

                int status = conn.getResponseCode();
                InputStream in = status == HttpURLConnection.HTTP_OK ? conn.getInputStream() : conn.getErrorStream();
                String responseText = in != null ? new String(in.readAllBytes(), StandardCharsets.UTF_8) : "";

                if (status != HttpURLConnection.HTTP_OK) {
                    lastError = p.name() + " HTTP " + status;
                    log.warn("[IA] {} respondió HTTP {}: {}", p.name(), status, shorten(responseText));
                    continue;
                }
                String content = extractMessageContent(responseText);
                if (content.isBlank()) {
                    lastError = p.name() + " devolvió contenido vacío";
                    log.warn("[IA] {} devolvió contenido vacío", p.name());
                    continue;
                }
                return content;
            } catch (IOException e) {
                lastError = p.name() + ": " + e.getMessage();
                log.warn("[IA] Error de red con {}: {}", p.name(), e.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        throw new IOException("Todas las API keys de IA fallaron (" + lastError + ")");
    }
}
