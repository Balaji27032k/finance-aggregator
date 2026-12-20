# MCP connector for AI chatbots

The backend serves a [Model Context Protocol](https://modelcontextprotocol.io) endpoint at `POST /mcp` (Streamable HTTP, stateless, JSON responses). A chatbot that supports remote MCP servers can then read your transactions and, if you allow it, label them.

## Tools

| Tool | Kind | What it does |
|---|---|---|
| `get_summary` | read | Totals, top payees, category/mode/bank breakdowns, recurring payments, balances, projection for a date range |
| `search_transactions` | read | Filter by date, direction, category, source, free text, amount; paged; each item has a `groupId` |
| `spend_on` | read | How much went on one thing ("tea"), counting only the matching share of split payments |
| `list_categories` | read | Built-in and in-use category names |
| `get_data_health` | read | Counts and latest timestamps per source and bank |
| `get_money_profile` | read | Goals, safety net, holdings, loans, rate assumptions |
| `get_market_rates` | read | Cached interest rates |
| `label_transaction` | write | Set or clear the category and/or description of one transaction |
| `split_transaction` | write | Split one payment across 2-6 categories (must add up to the amount) |

Set `MCP_WRITES_ENABLED=false` to remove the two write tools.

## Security model
- `/mcp` accepts only `Authorization: Bearer <MCP_ACCESS_TOKEN>`. The token is separate from the admin login and from phone tokens; none of those open `/mcp`, and this token opens nothing else.
- The connector is off unless `MCP_ACCESS_TOKEN` is at least 32 characters.
- Wrong or missing tokens get 401 and count against the per-IP anonymous rate limit (5 per minute). Valid calls share a 300 per minute limit.
- Everything a tool returns is sent to the chatbot's provider (Google, xAI, Anthropic, OpenAI). Raw SMS and e-mail text is never returned; account numbers are the last four digits only. Payee names, notes, references and balances are returned.
- Payee names and notes come from bank messages, so the server tells the model to treat them as data, not instructions. Writes are idempotent and only change the user's category, description and split.
- Every tool call is logged (tool name and, for writes, the transaction id); arguments are not logged.
- A label set here can be overwritten if the phone later re-sends a different label for the same event.

## Set up
1. Create a token (PowerShell): `$b = New-Object byte[] 36; [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($b); [Convert]::ToBase64String($b) -replace '[+/=]',''`
2. Put it in `.env` as `MCP_ACCESS_TOKEN=...` for local use, and add `MCP_ACCESS_TOKEN` in the Render dashboard (Environment).
3. Deploy. Check from a terminal:
   ```
   curl -s https://<service>.onrender.com/mcp -H "Authorization: Bearer <token>" -H "Content-Type: application/json" -d '{"jsonrpc":"2.0","id":1,"method":"tools/list"}'
   ```
4. Test interactively with the MCP Inspector: `npx @modelcontextprotocol/inspector`, transport "Streamable HTTP", URL `https://<service>.onrender.com/mcp`, header `Authorization: Bearer <token>`.

The Render free plan sleeps after 15 minutes without traffic and takes a minute or more to wake, so the first tool call after a pause can time out; retry it.

## Connecting clients
Client support changes often; check each product's current MCP documentation. The server needs a client that can send a custom `Authorization` header.

- **Claude Code**: `claude mcp add --transport http finance https://<service>.onrender.com/mcp --header "Authorization: Bearer <token>"`
- **Gemini CLI**: in `~/.gemini/settings.json` add
  ```json
  { "mcpServers": { "finance": { "httpUrl": "https://<service>.onrender.com/mcp", "headers": { "Authorization": "Bearer <token>" } } } }
  ```
- **Grok / OpenAI / Anthropic APIs**: pass the URL as a remote MCP server tool with the bearer token as its authorization value.
- **Claude web/desktop custom connectors and ChatGPT connectors** expect an OAuth sign-in rather than a pasted token. They need OAuth support in this server (planned next); until then use a client above, or a local bridge such as `npx mcp-remote https://<service>.onrender.com/mcp --header "Authorization: Bearer <token>"` in Claude Desktop's config.

The Oracle VM Caddy template exposes only the phone paths and `/actuator/health`; add `/mcp` to its `@allowed` list if you serve the connector from there.
