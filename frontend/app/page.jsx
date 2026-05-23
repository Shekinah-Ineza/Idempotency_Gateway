"use client";

import { useState } from "react";
import "./styles.css";

export default function Home() {
  const [key, setKey] = useState("demo-key-100");
  const [amount, setAmount] = useState("100");
  const [currency, setCurrency] = useState("GHS");
  const [result, setResult] = useState(null);
  const [loading, setLoading] = useState(false);

  async function submitPayment() {
    setLoading(true);
    setResult(null);
    const startedAt = performance.now();
    try {
      const response = await fetch("http://localhost:8080/process-payment", {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "Idempotency-Key": key,
        },
        body: JSON.stringify({ amount: Number(amount), currency }),
      });
      const body = await response.json();
      setResult({
        status: response.status,
        cacheHit: response.headers.get("X-Cache-Hit"),
        elapsedMs: Math.round(performance.now() - startedAt),
        body,
      });
    } catch (error) {
      setResult({ error: error.message });
    } finally {
      setLoading(false);
    }
  }

  return (
    <main className="page">
      <section className="card">
        <p className="eyebrow">FinSafe Transactions Ltd.</p>
        <h1>Idempotency Gateway Demo</h1>
        <p>
          Send the same key twice to see the first request take about two seconds and the replay return immediately
          with <code>X-Cache-Hit: true</code>.
        </p>

        <label>
          Idempotency-Key
          <input value={key} onChange={(event) => setKey(event.target.value)} />
        </label>
        <label>
          Amount
          <input value={amount} onChange={(event) => setAmount(event.target.value)} />
        </label>
        <label>
          Currency
          <input value={currency} onChange={(event) => setCurrency(event.target.value.toUpperCase())} />
        </label>

        <button onClick={submitPayment} disabled={loading || !key}>
          {loading ? "Processing..." : "Process payment"}
        </button>

        {result && (
          <pre className="result">{JSON.stringify(result, null, 2)}</pre>
        )}
      </section>
    </main>
  );
}
