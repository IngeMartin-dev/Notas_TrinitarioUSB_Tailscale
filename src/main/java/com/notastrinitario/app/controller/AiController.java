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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import jakarta.annotation.PostConstruct;

/**
 * Proxy hacia la API de Gemini (endpoint compatible con OpenAI, chat/completions)
 * para generar planes de estudio. La API key vive SOLO en el backend (.env),
 * de modo que el frontend nunca la ve.
 *
 *  - POST /api/ai/study-plan-stream       → reenvía el stream SSE de Gemini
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

    /** Endpoint + modelo + API key de Gemini. */
    private record Provider(String name, String url, String model, String key, boolean bearer, String reasoning) {}

    /**
     * Devuelve el proveedor Gemini (lista vacia si no hay key). La key se lee de
     * app.ai.gemini-api-key (que sale de NOTAS_GEMINI_API_KEY en el .env). Se lee en cada peticion.
     */
    private List<Provider> providers() {
        AppProperties.Ai ai = appProperties.getAi();
        // Solo se lee app.ai.gemini-api-key (viene de NOTAS_GEMINI_API_KEY en el .env). Se evita a proposito
        // GEMINI_API_KEY porque otras herramientas (Gemini CLI, etc.) la usan con otro valor.
        String key = ai != null ? cleanKey(ai.getGeminiApiKey()) : "";
        if (key.isEmpty()) return List.of();

        String url = ai != null && ai.getGeminiUrl() != null && !ai.getGeminiUrl().isBlank()
                ? ai.getGeminiUrl()
                : "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions";
        String model = ai != null && ai.getGeminiModel() != null && !ai.getGeminiModel().isBlank()
                ? ai.getGeminiModel() : "gemini-3.1-flash-lite";
        String reasoning = ai != null && ai.getGeminiReasoningEffort() != null ? ai.getGeminiReasoningEffort().trim() : "";
        return List.of(new Provider("Gemini", url, model, key, true, reasoning.replaceAll("[^A-Za-z]", "")));
    }

    private static void applyAuth(HttpURLConnection conn, Provider p) {
        if (p.bearer()) conn.setRequestProperty("Authorization", "Bearer " + p.key());
        else conn.setRequestProperty("x-goog-api-key", p.key());
    }

    /** Quita espacios, saltos de linea (CRLF de Windows) y comillas que a veces quedan en el .env. */
    private static String cleanKey(String raw) {
        if (raw == null) return "";
        String k = raw.trim();
        if (k.regionMatches(true, 0, "Bearer ", 0, 7)) k = k.substring(7);
        // Quita comillas (simples, dobles o tipograficas) y espacios sueltos en los extremos,
        // aunque haya quedado una sola (p. ej. copiada junto con el comando de curl).
        k = k.replaceAll("^[\\s\"'\u2018\u2019\u201C\u201D`]+|[\\s\"'\u2018\u2019\u201C\u201D`]+$", "");
        return k;
    }

    /** Se ejecuta UNA vez al arrancar y deja claro en los logs si falta la key. */
    @PostConstruct
    public void checkAiConfigOnStartup() {
        List<Provider> list = providers();
        if (list.isEmpty()) {
            log.warn("========================================================================");
            log.warn(" [IA] La API key de Gemini NO esta configurada.");
            log.warn(" [IA] La generacion de planes de estudio con IA NO va a funcionar.");
            log.warn(" [IA] Define NOTAS_GEMINI_API_KEY=tu_key en el archivo .env");
            log.warn("========================================================================");
        } else {
            String k = list.get(0).key();
            boolean formatoConocido = k.startsWith("AIza") || k.startsWith("AQ.");
            log.info("[IA] Gemini configurado (modelo: {}). Key: {} caracteres, prefijo \"{}\", termina en \"{}\".",
                    list.get(0).model(), k.length(), k.length() > 3 ? k.substring(0, 3) : "?",
                    k.length() > 4 ? k.substring(k.length() - 4) : "????");
            if (!formatoConocido || k.length() < 30 || k.matches(".*[^A-Za-z0-9_.-].*")) {
                log.warn("[IA] La key no tiene un formato de Gemini conocido (AIza... o AQ....) o trae espacios/comillas. "
                        + "Revisa NOTAS_GEMINI_API_KEY en el .env.");
            }
        }
    }

    /** Mensaje corto para el usuario segun el codigo HTTP del proveedor. */
    private String userMessageForStatus(int status) {
        if (status == 429) return "Límite de solicitudes alcanzado. Espera unos minutos e intenta de nuevo.";
        if (status == 401 || status == 403) return "La API key de Gemini es inválida o no tiene permisos. Contacta al administrador.";
        if (status == 400) return "Gemini rechazó la solicitud (revisa que la API key y el modelo sean válidos). Contacta al administrador.";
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

    /** Extrae message.content de una respuesta OpenAI/Gemini NO streaming. */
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
    private String buildBody(Provider p, String messagesJson, double temperature, int maxTokens, boolean stream) {
        return "{\"model\":" + jsonStr(p.model())
                + ",\"messages\":" + messagesJson
                + ",\"temperature\":" + temperature
                + ",\"max_tokens\":" + maxTokens
                + (p.reasoning() != null && !p.reasoning().isEmpty()
                        ? ",\"reasoning_effort\":" + jsonStr(p.reasoning()) : "")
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

    /** Tiempo máximo (ms) sin recibir NINGÚN dato nuevo de Gemini durante el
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
            String msg = "No hay API key de Gemini configurada. Define NOTAS_GEMINI_API_KEY en el .env.";
            log.warn("[IA] {}", msg);
            writeSseError(out, msg);
            writeDoneMarker(out);
            return;
        }

        String lastUserMsg = "La IA no devolvió contenido. Por favor intenta generar el plan de nuevo.";
        long totalBytesForwarded = 0;
        final long t0 = System.currentTimeMillis();
        long firstByteMs = -1;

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
                    applyAuth(conn, p);
                    conn.setRequestProperty("Accept", "text/event-stream");
                    conn.setConnectTimeout(30000);
                    conn.setReadTimeout(STREAM_READ_TIMEOUT_MS);
                    conn.setChunkedStreamingMode(0);

                    String payload = buildBody(p, messagesJson, temperature, maxTokens, true);
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(payload.getBytes(StandardCharsets.UTF_8));
                        os.flush();
                    }

                    int status = conn.getResponseCode();
                    log.info("[IA] {} ({}) respondió HTTP {} a los {} ms", p.name(), p.model(), status,
                            System.currentTimeMillis() - t0);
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
                                if (firstByteMs < 0) firstByteMs = System.currentTimeMillis() - t0;
                                out.write(buf, 0, read);
                                out.flush();
                                totalBytesForwarded += read;
                            }
                        }
                    }

                    if (totalBytesForwarded > 0) {
                        log.info("[IA] Plan generado: primer texto a los {} ms, total {} ms, {} bytes.",
                                firstByteMs, System.currentTimeMillis() - t0, totalBytesForwarded);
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
            throw new IOException("No hay API key de Gemini configurada. Define NOTAS_GEMINI_API_KEY en el .env.");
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
                applyAuth(conn, p);
                conn.setRequestProperty("Accept", "application/json");
                conn.setConnectTimeout(30000);
                conn.setReadTimeout(120000);

                String payload = buildBody(p, messagesJson, temperature, maxTokens, false);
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
        throw new IOException("Falló la petición a la IA (" + lastError + ")");
    }
}
