import { getApiBaseUrl, ApiError, type ChatMessage } from "@/lib/api";

export type StreamChatHandlers = {
  onUserMessage?: (message: ChatMessage) => void;
  onToken?: (token: string) => void;
  onAssistantMessage?: (message: ChatMessage) => void;
  onDone?: () => void;
  onError?: (error: Error) => void;
  signal?: AbortSignal;
};

export async function streamChatMessage(
  sessionId: string,
  content: string,
  handlers: StreamChatHandlers = {}
): Promise<void> {
  const res = await fetch(
    `${getApiBaseUrl()}/api/chat/sessions/${sessionId}/messages`,
    {
      method: "POST",
      credentials: "include",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ content }),
      signal: handlers.signal,
    }
  );

  if (!res.ok) {
    let message = res.statusText;
    try {
      const data = await res.json();
      message = data.message ?? data.error ?? message;
    } catch {
      // ignore
    }
    throw new ApiError(res.status, message);
  }

  if (!res.body) {
    throw new Error("No response body for SSE stream");
  }

  const reader = res.body.getReader();
  const decoder = new TextDecoder();
  let buffer = "";
  let receivedAssistantOrDone = false;

  while (true) {
    const { done, value } = await reader.read();
    if (done) break;

    buffer += decoder.decode(value, { stream: true });
    const parts = buffer.split(/\r?\n\r?\n/);
    buffer = parts.pop() ?? "";

    for (const part of parts) {
      if (!part.trim()) continue;

      const lines = part.split(/\r?\n/);
      let event = "message";
      const dataLines: string[] = [];

      for (const line of lines) {
        if (line.startsWith(":")) {
          continue;
        }
        if (line.startsWith("event:")) {
          event = line.slice(6).trim();
        } else if (line.startsWith("data:")) {
          dataLines.push(line.slice(5).trimStart());
        }
      }

      const data = dataLines.join("\n");
      if (!data) continue;

      if (event === "error") {
        let errorMessage = data;
        try {
          const parsed = JSON.parse(data) as { message?: string };
          if (parsed.message) {
            errorMessage = parsed.message;
          }
        } catch {
          // use raw string
        }
        const err = new Error(errorMessage || "Failed to generate response");
        handlers.onError?.(err);
        throw err;
      }

      try {
        if (event === "token") {
          let tokenStr = data;
          if (data.startsWith('"') && data.endsWith('"')) {
            try {
              tokenStr = JSON.parse(data);
            } catch {
              tokenStr = data;
            }
          }
          handlers.onToken?.(tokenStr);
        } else if (event === "user_message") {
          handlers.onUserMessage?.(JSON.parse(data) as ChatMessage);
        } else if (event === "assistant_message") {
          receivedAssistantOrDone = true;
          handlers.onAssistantMessage?.(JSON.parse(data) as ChatMessage);
        } else if (event === "done") {
          receivedAssistantOrDone = true;
          handlers.onDone?.();
        }
      } catch (err) {
        console.error("SSE parse error for event:", event, err);
        handlers.onError?.(
          err instanceof Error ? err : new Error("Failed to parse SSE event")
        );
      }
    }
  }

  if (!receivedAssistantOrDone) {
    const err = new Error("Response stream ended before completion. Please try again.");
    handlers.onError?.(err);
    throw err;
  }

  handlers.onDone?.();
}
