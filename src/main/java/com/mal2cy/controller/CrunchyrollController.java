package com.mal2cy.controller;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.mal2cy.service.CrunchyrollService;
import com.mal2cy.service.CrunchyrollTvAuthService;

@RestController
@RequestMapping("/auth/crunchyroll")
public class CrunchyrollController {

    private final CrunchyrollService crunchyrollService;
    private final CrunchyrollTvAuthService tvAuthService;

    public CrunchyrollController(CrunchyrollService crunchyrollService, CrunchyrollTvAuthService tvAuthService) {
        this.crunchyrollService = crunchyrollService;
        this.tvAuthService = tvAuthService;
    }

    @GetMapping("/validate")
    public ResponseEntity<Map<String, Object>> validate() throws IOException {
        List<Map<String, Object>> watchlist = crunchyrollService.getWatchlist();
        return ResponseEntity.ok(Map.of(
                "status", "ok",
                "accountId", crunchyrollService.getAccountId(),
                "watchlistCount", watchlist.size(),
                "tvLoginActivated", tvAuthService.isActivated()));
    }

    /**
     * Starts the one-time TV-style activation. Open this in a browser, then enter the
     * returned code at crunchyroll.com/activate; the app picks up the login by itself.
     */
    @GetMapping("/activate")
    public ResponseEntity<?> activate(@RequestHeader(value = "Accept", required = false) String accept) throws IOException {
        CrunchyrollTvAuthService.Activation activation = tvAuthService.startActivation();
        if (accept != null && accept.contains("text/html")) {
            return ResponseEntity.ok().contentType(MediaType.TEXT_HTML).body(activationPage(activation));
        }
        return ResponseEntity.ok(describe(activation));
    }

    @GetMapping("/activate/status")
    public ResponseEntity<Map<String, Object>> activationStatus() {
        CrunchyrollTvAuthService.Activation activation = tvAuthService.getActivation();
        if (activation == null) {
            return ResponseEntity.ok(Map.of(
                    "status", tvAuthService.isActivated() ? "activated" : "not_started"));
        }
        return ResponseEntity.ok(describe(activation));
    }

    /**
     * A small page for a phone or browser: shows the code, links to the Crunchyroll
     * activation page, and says when the login has gone through.
     */
    private String activationPage(CrunchyrollTvAuthService.Activation activation) {
        String code = escape(activation.userCode());
        String url = CrunchyrollTvAuthService.ACTIVATION_URL;
        return """
                <!DOCTYPE html>
                <html lang="en"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <title>mal2cy: activate Crunchyroll</title>
                <style>
                  body{font-family:system-ui,sans-serif;max-width:28rem;margin:2rem auto;padding:0 1rem;line-height:1.5;color:#222}
                  .code{font-size:2.4rem;font-weight:700;letter-spacing:.2em;text-align:center;padding:1rem;border:2px dashed #f47521;border-radius:.5rem;margin:1rem 0}
                  a.button{display:block;text-align:center;background:#f47521;color:#fff;padding:.8rem;border-radius:.5rem;text-decoration:none;font-weight:600}
                  #status{margin-top:1.5rem;font-weight:600}
                </style></head><body>
                <h1>Connect mal2cy to Crunchyroll</h1>
                <p>1. Open the Crunchyroll activation page (sign in there if it asks).</p>
                <a class="button" href="%s" target="_blank" rel="noopener">Open crunchyroll.com/activate</a>
                <p>2. Enter this code:</p>
                <div class="code">%s</div>
                <p id="status">Waiting for the code to be entered…</p>
                <script>
                  const messages = {
                    activated: "Done. mal2cy is connected; you can close this page.",
                    expired: "The code expired. Reload this page to get a new one.",
                    failed: "Activation failed. Reload this page to try again."
                  };
                  async function check() {
                    try {
                      const r = await fetch("activate/status", {headers: {Accept: "application/json"}});
                      const s = await r.json();
                      if (messages[s.status]) {
                        document.getElementById("status").textContent = messages[s.status] + (s.message ? " (" + s.message + ")" : "");
                        return;
                      }
                    } catch (e) {}
                    setTimeout(check, 4000);
                  }
                  setTimeout(check, 4000);
                </script>
                </body></html>
                """.formatted(url, code);
    }

    private static String escape(String value) {
        return value == null ? "" : value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private Map<String, Object> describe(CrunchyrollTvAuthService.Activation activation) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", activation.status());
        body.put("code", activation.userCode());
        body.put("enterCodeAt", CrunchyrollTvAuthService.ACTIVATION_URL);
        body.put("expiresAt", activation.expiresAt().toString());
        if (activation.message() != null) {
            body.put("message", activation.message());
        }
        return body;
    }
}
