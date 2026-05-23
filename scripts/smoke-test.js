const http = require("http");
const { spawn } = require("child_process");

const server = spawn("npm", ["start"], {
  shell: true,
  stdio: ["ignore", "pipe", "pipe"],
});

function stopServer() {
  if (process.platform === "win32") {
    spawn("taskkill", ["/pid", String(server.pid), "/f", "/t"], { shell: true, stdio: "ignore" });
  } else {
    server.kill("SIGTERM");
  }
}

function request(key, body) {
  const json = JSON.stringify(body);
  return new Promise((resolve, reject) => {
    const req = http.request(
      {
        hostname: "localhost",
        port: 8080,
        path: "/process-payment",
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "Content-Length": Buffer.byteLength(json),
          "Idempotency-Key": key,
        },
      },
      (res) => {
        let data = "";
        res.on("data", (chunk) => (data += chunk));
        res.on("end", () => resolve({ status: res.statusCode, headers: res.headers, body: data }));
      }
    );
    req.on("error", reject);
    req.write(json);
    req.end();
  });
}

function waitForServer() {
  return new Promise((resolve, reject) => {
    const deadline = Date.now() + 10000;
    const check = () => {
      http
        .get("http://localhost:8080/health", (res) => {
          res.resume();
          resolve();
        })
        .on("error", () => {
          if (Date.now() > deadline) {
            reject(new Error("Server did not start in time."));
          } else {
            setTimeout(check, 250);
          }
        });
    };
    check();
  });
}

(async () => {
  try {
    await waitForServer();

    const first = await request("smoke-test-key", { amount: 100, currency: "GHS" });
    const duplicate = await request("smoke-test-key", { amount: 100, currency: "GHS" });
    const conflict = await request("smoke-test-key", { amount: 500, currency: "GHS" });
    const [inFlightA, inFlightB] = await Promise.all([
      request("smoke-test-in-flight", { amount: 200, currency: "GHS" }),
      request("smoke-test-in-flight", { amount: 200, currency: "GHS" }),
    ]);

    if (first.status !== 201) throw new Error(`Expected first status 201, got ${first.status}`);
    if (duplicate.status !== 201) throw new Error(`Expected duplicate status 201, got ${duplicate.status}`);
    if (duplicate.headers["x-cache-hit"] !== "true") throw new Error("Expected duplicate X-Cache-Hit header.");
    if (first.body !== duplicate.body) throw new Error("Expected duplicate response body to match first response.");
    if (conflict.status !== 422) throw new Error(`Expected conflict status 422, got ${conflict.status}`);
    if (inFlightA.status !== 201 || inFlightB.status !== 201) throw new Error("Expected both in-flight requests to succeed.");
    if (inFlightA.body !== inFlightB.body) throw new Error("Expected in-flight duplicate response bodies to match.");
    if (![inFlightA.headers["x-cache-hit"], inFlightB.headers["x-cache-hit"]].includes("true")) {
      throw new Error("Expected one in-flight duplicate to be marked as a cache hit.");
    }

    console.log("Smoke test passed.");
  } finally {
    stopServer();
  }
})().catch((error) => {
  console.error(error);
  stopServer();
  process.exit(1);
});
