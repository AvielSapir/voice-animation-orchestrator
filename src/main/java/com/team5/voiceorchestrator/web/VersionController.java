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

    public static final String APP_VERSION = "V1.10";
    public static final String PUSH_DATE = "2026-12-28 19:36 (IST)";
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
                            overflow: hidden;
                            display: flex;
                            align-items: center;
                            justify-content: center;
                            background: #FFFFFF;
                            color: #111827;
                            font-family: -apple-system, BlinkMacSystemFont, "Inter", "Segoe UI", sans-serif;
                        }
                        canvas#dotBg {
                            position: fixed;
                            inset: 0;
                            width: 100%%;
                            height: 100%%;
                            pointer-events: none;
                            z-index: 0;
                        }
                        .box {
                            position: relative;
                            z-index: 1;
                            text-align: center;
                            padding: 36px 48px;
                            background: rgba(255, 255, 255, 0.92);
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
                    <canvas id="dotBg"></canvas>
                    <div class="box">
                        <div class="label">%s</div>
                        <div class="ver">%s</div>
                        <div class="date">Pushed: %s</div>
                    </div>
                    <script>
                        const bg = document.getElementById("dotBg");
                        const ctx = bg.getContext("2d");
                        let mx = -9999, my = -9999;
                        const spacing = 26, baseR = 1.05, maxR = 3.4, radius = 115;
                        function resize() {
                            const dpr = window.devicePixelRatio || 1;
                            bg.width = window.innerWidth * dpr;
                            bg.height = window.innerHeight * dpr;
                            ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
                        }
                        resize();
                        window.addEventListener("resize", resize);
                        window.addEventListener("mousemove", e => { mx = e.clientX; my = e.clientY; });
                        window.addEventListener("mouseleave", () => { mx = -9999; my = -9999; });
                        function renderBg() {
                            ctx.clearRect(0, 0, window.innerWidth, window.innerHeight);
                            for (let y = spacing / 2; y < window.innerHeight; y += spacing) {
                                for (let x = spacing / 2; x < window.innerWidth; x += spacing) {
                                    const d = Math.hypot(x - mx, y - my);
                                    const t = d < radius ? (1 - d / radius) : 0;
                                    const r = baseR + t * t * (maxR - baseR);
                                    ctx.fillStyle = `rgba(17, 24, 39, ${0.14 + t * 0.28})`;
                                    ctx.beginPath();
                                    ctx.arc(x, y, r, 0, Math.PI * 2);
                                    ctx.fill();
                                }
                            }
                            requestAnimationFrame(renderBg);
                        }
                        requestAnimationFrame(renderBg);
                    </script>
                </body>
                </html>
                """.formatted(SERVICE_NAME, SERVICE_NAME, APP_VERSION, PUSH_DATE);
    }
}
