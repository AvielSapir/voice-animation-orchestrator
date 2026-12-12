package com.team5.voiceorchestrator.web;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Exposes a clean deployment version endpoint and HTML page so production Railway
 * deployments can be verified immediately.
 */
@RestController
public class VersionController {

    public static final String APP_VERSION = "V1.0";
    public static final String PUSH_DATE = "2026-12-12 22:30 (IST)";
    public static final String SERVICE_NAME = "voice-animation-orchestrator";

    @GetMapping(value = "/api/version", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, String> getVersionJson() {
        return Map.of(
                "service", SERVICE_NAME,
                "version", APP_VERSION,
                "pushedAt", PUSH_DATE
        );
    }

    @GetMapping(value = "/version", produces = MediaType.TEXT_HTML_VALUE)
    public String getVersionPage() {
        return """
                <!DOCTYPE html>
                <html lang="en">
                <head>
                    <meta charset="UTF-8">
                    <meta name="viewport" content="width=device-width, initial-scale=1.0">
                    <title>Version — %s</title>
                    <style>
                        body {
                            margin: 0;
                            min-height: 100vh;
                            display: flex;
                            align-items: center;
                            justify-content: center;
                            background: #FFFFFF;
                            color: #111827;
                            font-family: -apple-system, BlinkMacSystemFont, "Inter", "Segoe UI", sans-serif;
                        }
                        .box {
                            text-align: center;
                            padding: 36px 48px;
                            border: 1px solid #E5E7EB;
                            border-radius: 16px;
                        }
                        .label {
                            font-size: 0.85rem;
                            text-transform: uppercase;
                            letter-spacing: 0.08em;
                            color: #6B7280;
                            margin-bottom: 10px;
                        }
                        .ver {
                            font-size: 2.5rem;
                            font-weight: 700;
                            margin: 0 0 10px 0;
                        }
                        .date {
                            font-size: 0.95rem;
                            color: #4B5563;
                        }
                    </style>
                </head>
                <body>
                    <div class="box">
                        <div class="label">%s</div>
                        <div class="ver">%s</div>
                        <div class="date">Pushed: %s</div>
                    </div>
                </body>
                </html>
                """.formatted(SERVICE_NAME, SERVICE_NAME, APP_VERSION, PUSH_DATE);
    }
}
