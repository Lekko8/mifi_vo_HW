package com.example.tasktracker.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Сквозной (E2E) сценарий через публичный HTTP API приложения.
 *
 * <p>Тесты запускаются Maven Failsafe (профиль {@code e2e}) против уже работающего
 * экземпляра приложения. В CI это контейнер, собранный из того Docker-образа,
 * который затем публикуется в registry.</p>
 *
 * <p>Адрес берётся из системного свойства {@code e2e.baseUrl} или переменной окружения
 * {@code E2E_BASE_URL}; по умолчанию — {@code http://localhost:8080}.</p>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class TaskTrackerE2eIT {

    private static final String BASE_URL = System.getProperty(
            "e2e.baseUrl",
            System.getenv().getOrDefault("E2E_BASE_URL", "http://localhost:8080"));

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private static final ObjectMapper JSON = new ObjectMapper();

    private static String title;
    private static long taskId;

    private static HttpResponse<String> send(String method, String path, String body)
            throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(BASE_URL + path))
                .timeout(Duration.ofSeconds(10))
                .header("Accept", "application/json");
        if (body != null) {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static JsonNode json(HttpResponse<String> response) throws IOException {
        return JSON.readTree(response.body());
    }

    @Test
    @Order(1)
    @DisplayName("E2E: /actuator/health отвечает UP")
    void healthIsUp() throws Exception {
        HttpResponse<String> response = send("GET", "/actuator/health", null);

        assertEquals(200, response.statusCode(), response.body());
        assertEquals("UP", json(response).path("status").asText());
    }

    @Test
    @Order(2)
    @DisplayName("E2E: /api/info сообщает приложение и Java 21")
    void infoReportsApplication() throws Exception {
        HttpResponse<String> response = send("GET", "/api/info", null);

        assertEquals(200, response.statusCode(), response.body());
        JsonNode info = json(response);
        assertEquals("task-tracker", info.path("application").asText());
        assertEquals("1.0.0", info.path("version").asText());
        assertTrue(info.path("javaVersion").asText().startsWith("21"),
                "приложение должно работать на Java 21: " + info.path("javaVersion").asText());
    }

    @Test
    @Order(3)
    @DisplayName("E2E: POST /api/tasks создаёт задачу")
    void createTask() throws Exception {
        title = "E2E: подготовить релиз " + System.currentTimeMillis();
        HttpResponse<String> response = send(
                "POST", "/api/tasks", JSON.writeValueAsString(Map.of("title", title)));

        assertEquals(201, response.statusCode(), response.body());
        JsonNode task = json(response);
        taskId = task.path("id").asLong();
        assertTrue(taskId > 0, "id должен быть положительным");
        assertEquals(title, task.path("title").asText());
        assertFalse(task.path("done").asBoolean());
    }

    @Test
    @Order(4)
    @DisplayName("E2E: созданная задача читается по id и присутствует в списке")
    void createdTaskIsReadable() throws Exception {
        HttpResponse<String> single = send("GET", "/api/tasks/" + taskId, null);
        assertEquals(200, single.statusCode(), single.body());
        assertEquals(title, json(single).path("title").asText());

        HttpResponse<String> list = send("GET", "/api/tasks", null);
        assertEquals(200, list.statusCode(), list.body());
        boolean found = false;
        for (JsonNode node : json(list)) {
            if (node.path("id").asLong() == taskId) {
                found = true;
                assertEquals(title, node.path("title").asText());
            }
        }
        assertTrue(found, "задача должна быть в списке GET /api/tasks");
    }

    @Test
    @Order(5)
    @DisplayName("E2E: PATCH /api/tasks/{id} переводит задачу в выполненную")
    void completeTask() throws Exception {
        HttpResponse<String> patch = send("PATCH", "/api/tasks/" + taskId, "{\"done\":true}");
        assertEquals(200, patch.statusCode(), patch.body());
        assertTrue(json(patch).path("done").asBoolean());

        HttpResponse<String> reread = send("GET", "/api/tasks/" + taskId, null);
        assertEquals(200, reread.statusCode(), reread.body());
        assertTrue(json(reread).path("done").asBoolean(), "новый статус должен сохраниться");
    }

    @Test
    @Order(6)
    @DisplayName("E2E: DELETE /api/tasks/{id} удаляет задачу (204, затем 404)")
    void deleteTask() throws Exception {
        HttpResponse<String> delete = send("DELETE", "/api/tasks/" + taskId, null);
        assertEquals(204, delete.statusCode(), delete.body());

        HttpResponse<String> missing = send("GET", "/api/tasks/" + taskId, null);
        assertEquals(404, missing.statusCode(), missing.body());
    }

    @Test
    @Order(7)
    @DisplayName("E2E: пустой заголовок задачи отклоняется с 400")
    void blankTitleIsRejected() throws Exception {
        HttpResponse<String> response = send("POST", "/api/tasks", "{\"title\":\"   \"}");

        assertEquals(400, response.statusCode(), response.body());
    }
}
