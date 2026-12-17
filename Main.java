import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Enumeration;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class Main {
    private static final int PORT = 8080;

    private static final HttpClient CLIENT = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .build();

    private static final ScheduledExecutorService STATUS_TIMER =
        Executors.newSingleThreadScheduledExecutor();

    private static int activeRequests = 0;
    private static long workingSince = 0;
    private static int spinnerPosition = 0;
    private static String lastResult = "Waiting for a question";
    private static String lastIndicator = "IDLE";

    public static void main(String[] args) throws IOException {
        HttpServer server = HttpServer.create(
            new InetSocketAddress("0.0.0.0", PORT), 0
        );

        server.createContext("/", Main::serveFile);
        server.createContext("/api/ask", Main::askModel);

        var executor = Executors.newFixedThreadPool(4);
        server.setExecutor(executor);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            STATUS_TIMER.shutdownNow();
            server.stop(0);
            executor.shutdownNow();
            System.out.println();
        }));

        server.start();

        System.out.println("AskClef is running.");
        System.out.println("This computer: http://localhost:" + PORT);

        printNetworkAddresses(PORT);

        System.out.println("Press Control+C to stop.");
        System.out.println();

        STATUS_TIMER.scheduleAtFixedRate(
            Main::printModelStatus,
            0,
            1,
            TimeUnit.SECONDS
        );
    }

    private static synchronized void beginRequest() {
        if (activeRequests == 0) {
            workingSince = System.nanoTime();
            spinnerPosition = 0;
        }

        activeRequests++;
        printModelStatus();
    }

    private static synchronized void endRequest(boolean success) {
        activeRequests--;

        lastIndicator = success ? "OK" : "ERROR";

        lastResult = success
            ? "Last model request succeeded"
            : "Last model request failed";

        printModelStatus();
    }

    private static synchronized void printModelStatus() {
        String message;

        if (activeRequests > 0) {
            String[] frames = {"|", "/", "-", "\\"};
            String frame = frames[spinnerPosition];

            spinnerPosition = (spinnerPosition + 1) % frames.length;

            long elapsedSeconds =
                (System.nanoTime() - workingSince) / 1_000_000_000;

            message = "[" + frame + "] WORKING | "
                + activeRequests + " active request(s) | "
                + elapsedSeconds + "s elapsed";
        } else {
            message = "[" + lastIndicator + "] IDLE | " + lastResult;
        }

        System.out.print("\r" + String.format("%-100s", message));
        System.out.flush();
    }

    private static void printNetworkAddresses(int port) {
        boolean found = false;

        try {
            Enumeration<NetworkInterface> interfaces =
                NetworkInterface.getNetworkInterfaces();

            if (interfaces != null) {
                while (interfaces.hasMoreElements()) {
                    NetworkInterface network = interfaces.nextElement();

                    if (!network.isUp() || network.isLoopback()) {
                        continue;
                    }

                    var addresses = network.getInetAddresses();

                    while (addresses.hasMoreElements()) {
                        var address = addresses.nextElement();

                        if (
                            address instanceof Inet4Address &&
                            !address.isLoopbackAddress() &&
                            !address.isLinkLocalAddress()
                        ) {
                            System.out.println(
                                "Network (" + network.getDisplayName() +
                                "): http://" + address.getHostAddress() +
                                ":" + port
                            );

                            found = true;
                        }
                    }
                }
            }

            if (!found) {
                System.out.println(
                    "No network IPv4 address found. Check your Wi-Fi connection."
                );
            }
        } catch (SocketException error) {
            System.out.println("Could not detect network addresses.");
        }
    }

    private static void serveFile(HttpExchange exchange) throws IOException {
        if (!exchange.getRequestMethod().equals("GET")) {
            exchange.getResponseHeaders().set("Allow", "GET");
            sendText(exchange, 405, "Method not allowed.");
            return;
        }

        String filename;
        String contentType;

        switch (exchange.getRequestURI().getPath()) {
            case "/" -> {
                filename = "index.html";
                contentType = "text/html; charset=utf-8";
            }
            case "/script.js" -> {
                filename = "script.js";
                contentType = "text/javascript; charset=utf-8";
            }
            case "/style.css" -> {
                filename = "style.css";
                contentType = "text/css; charset=utf-8";
            }
            case "/ClefLogo.png" -> {
                filename = "ClefLogo.png";
                contentType = "image/png";
            }
            default -> {
                sendText(exchange, 404, "Not found.");
                return;
            }
        }

        byte[] content;

        try {
            content = readResource(filename);
        } catch (IOException error) {
            sendText(exchange, 500, "Could not read the requested file.");
            return;
        }

        if (content == null) {
            sendText(exchange, 404, "Missing file: " + filename);
            return;
        }

        send(exchange, 200, contentType, content);
    }

    private static byte[] readResource(String filename) throws IOException {
        try (
            InputStream resource =
                Main.class.getResourceAsStream("/" + filename)
        ) {
            if (resource != null) {
                return resource.readAllBytes();
            }
        }

        Path file = Path.of(filename);

        if (Files.isRegularFile(file)) {
            return Files.readAllBytes(file);
        }

        return null;
    }

    private static void askModel(HttpExchange exchange) throws IOException {
        if (!exchange.getRequestURI().getPath().equals("/api/ask")) {
            sendText(exchange, 404, "Not found.");
            return;
        }

        if (!exchange.getRequestMethod().equals("POST")) {
            exchange.getResponseHeaders().set("Allow", "POST");
            sendText(exchange, 405, "Method not allowed.");
            return;
        }

        String contentType =
            exchange.getRequestHeaders().getFirst("Content-Type");

        if (
            contentType == null ||
            !contentType.toLowerCase(Locale.ROOT)
                .startsWith("application/json")
        ) {
            sendText(exchange, 415, "Send the request as JSON.");
            return;
        }

        int maximumBytes = 64 * 1024;
        byte[] body;

        try (InputStream input = exchange.getRequestBody()) {
            body = input.readNBytes(maximumBytes + 1);
        }

        if (body.length > maximumBytes) {
            sendText(exchange, 413, "The question and context are too long.");
            return;
        }

        if (body.length == 0) {
            sendText(exchange, 400, "The request is empty.");
            return;
        }

        String result;
        int status;
        boolean success = false;

        beginRequest();

        try {
            HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(
                    "http://127.0.0.1:11434/v1/systemone"
                ))
                .timeout(Duration.ofMinutes(5))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();

            HttpResponse<String> response = CLIENT.send(
                request,
                HttpResponse.BodyHandlers.ofString(
                    StandardCharsets.UTF_8
                )
            );

            result = response.body();
            status = response.statusCode();
            success = status >= 200 && status < 300;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            result = "The request was interrupted.";
            status = 503;
        } catch (java.net.http.HttpTimeoutException error) {
            result = "The model took too long to respond. Please try again.";
            status = 504;
        } catch (IOException error) {
            result = "Could not reach Ollama. Make sure it is running.";
            status = 502;
        } finally {
            endRequest(success);
        }

        sendText(exchange, status, result);
    }

    private static void sendText(
        HttpExchange exchange,
        int status,
        String text
    ) throws IOException {
        send(
            exchange,
            status,
            "text/plain; charset=utf-8",
            text.getBytes(StandardCharsets.UTF_8)
        );
    }

    private static void send(
        HttpExchange exchange,
        int status,
        String contentType,
        byte[] content
    ) throws IOException {
        try {
            exchange.getResponseHeaders().set(
                "Content-Type", contentType
            );

            exchange.getResponseHeaders().set(
                "Cache-Control", "no-store"
            );

            exchange.getResponseHeaders().set(
                "X-Content-Type-Options", "nosniff"
            );

            exchange.sendResponseHeaders(status, content.length);

            try (var output = exchange.getResponseBody()) {
                output.write(content);
            }
        } finally {
            exchange.close();
        }
    }
}