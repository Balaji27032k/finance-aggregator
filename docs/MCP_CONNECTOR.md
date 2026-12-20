# MCP connector for AI chatbots

The backend serves a [Model Context Protocol](https://modelcontextprotocol.io) endpoint at `POST /mcp` (Streamable HTTP, stateless, JSON responses). A chatbot that supports remote MCP servers can then read your transactions and, if you allow it, label them.

## Tools

| Tool | Kind | What it does |
|---|---|---|
| `get_summary` | read | Totals, top payees, category/mode/bank breakdowns, recurring payments, balances, projection for a date range |
| `search_transactions` | read | Filter by date, direction, category, source, free text, amount; paged (max 100 per call); each item has a `groupId` |
| `export_transactions` | read | The complete history, oldest first, as compact rows in pages of up to 500; splits long date ranges itself; continue with `nextCursor` until `done` |
| `spend_on` | read | How much went on one thing ("tea"), counting only the matching share of split payments |
| `list_categories` | read | Built-in and in-use category names |
| `get_data_health` | read | Counts and latest timestamps per source and bank |
| `get_net_worth` | read | Latest balance of every bank account seen in messages plus accounts entered by hand, the total, month-by-month history, and a check that flags a likely missing account |
| `set_account_balance` | write | Record the balance of an account the messages cannot show (for example Post Office Savings); creates the account the first time |
| `get_money_profile` | read | Goals, safety net, holdings, loans, rate assumptions |
| `get_market_rates` | read | Cached interest rates |
| `list_needs_review` | read | Payments with no payee name or only a generic category (Other, P2P transfer, Money received), biggest first, that you have not labelled |
| `label_transaction` | write | Set or clear the category and/or description of one transaction |
| `label_transactions` | write | The same for up to 50 transactions in one call |
| `categorize_by_payee` | write | Give every payment to a payee one category (for example all Swiggy as Food & drinks); a dry run by default that only reports what would change |
| `split_transaction` | write | Split one payment across 2-6 categories (must add up to the amount) |

Set `MCP_WRITES_ENABLED=false` to remove the write tools.

**Learned categories.** When you have labelled at least two payments to the same payee with the same category (and at least 80% of your labels for that payee agree), the server gives your other unlabelled payments to that payee the same category if the built-in rules could only say Other, P2P transfer or Money received. Each transaction reports `categorySource`: `USER` (you chose it), `LEARNED` (copied from your earlier labels) or `AUTO` (built-in rules). Labelling something differently changes what is learned within about a minute.

**Export details.** `export_transactions` defaults to the earliest stored transaction through today, and returns `columns`, `rows`, `total`, `totalDebit` and `totalCredit` on every page. Pages are capped at 500 rows or about 100,000 characters, whichever comes first. The cursor carries the filters, so later calls need only `cursor`. Pages are position-based, so if data is imported while an export is in progress (for example a statement with old dates), start the export again for a consistent copy. The backend loads at most 10,000 transactions per date window, so once the history grows well beyond that, export in narrower `from`/`to` ranges.

## Security model
- `/mcp` accepts only `Authorization: Bearer ...` with either the static `MCP_ACCESS_TOKEN` or an OAuth access token issued by this server (see "OAuth sign-in" below). These are separate from the admin login and from phone tokens; none of those open `/mcp`, and these tokens open nothing else.
- The connector is off unless `MCP_ACCESS_TOKEN` is at least 32 characters.
- Wrong or missing tokens get 401 and count against the per-IP anonymous rate limit (5 per minute). Valid calls share a 300 per minute limit.
- Everything a tool returns is sent to the chatbot's provider (Google, xAI, Anthropic, OpenAI). Raw SMS and e-mail text is never returned; account numbers are the last four digits only. Payee names, notes, references and balances are returned.
- Payee names and notes come from bank messages, so the server tells the model to treat them as data, not instructions. Writes are idempotent and only change the user's category, description and split.
- Every tool call is logged (tool name and, for writes, the transaction id); arguments are not logged.
- A label set here can be overwritten if the phone later re-sends a different label for the same event.

## OAuth sign-in (Claude web/desktop, ChatGPT)
Apps that cannot paste a token use OAuth 2.1 with PKCE, served by this backend:

| Endpoint | Purpose |
|---|---|
| `/.well-known/oauth-protected-resource`, `/.well-known/oauth-authorization-server` | Discovery |
| `POST /oauth/register` | The app registers itself (dynamic client registration); only https redirect addresses, or http on localhost |
| `GET/POST /oauth/authorize` | The consent page: you sign in with your dashboard user name and password and choose whether the app may change transactions |
| `POST /oauth/token` | Code and refresh-token exchange |

- **You approve every connection.** The page shows the app's name and where you will be sent back; nothing is granted without your dashboard password (5 attempts per minute per IP).
- **Read-only or read and write** is chosen per connection with the tick box. A read-only connection does not even see `label_transaction` or `split_transaction`.
- **Tokens are signed, not stored**, so a Render restart does not sign you out. Access tokens last 1 hour, refresh tokens 30 days, authorization codes 5 minutes and work once.
- **To disconnect everything**, change `MCP_ACCESS_TOKEN` (it derives the signing key) and redeploy. Every OAuth grant and the static token stop working. Disabling a person on the People page stops that person's grants only.
- **Each person signs in with their own dashboard login**, and the chatbot then sees only that person's data. The static `MCP_ACCESS_TOKEN` always means the owner (the account set by `ADMIN_USERNAME`). OAuth grants issued before multi-user support also stay with the owner.
- It needs the owner's dashboard login (`ADMIN_USERNAME`, `ADMIN_PASSWORD_HASH`) to be configured; otherwise OAuth stays off and only the static token works.
- Render supplies the public address (`RENDER_EXTERNAL_URL`). Set `PUBLIC_BASE_URL` if you use a custom domain.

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
Client support changes often; check each product's current MCP documentation.

- **Claude (web and desktop)**: Settings > Connectors > Add custom connector, enter `https://<service>.onrender.com/mcp`, then sign in on the page that opens.
- **ChatGPT**: add a custom MCP connector (developer mode) with the same URL and choose OAuth.
- **Claude Code**: `claude mcp add --transport http finance https://<service>.onrender.com/mcp --header "Authorization: Bearer <token>"`
- **Gemini (app, with a client ID and secret)**: Gemini does not register itself, so it asks for an OAuth client ID and secret. Set `OAUTH_CLIENT_ID` (any name) and `OAUTH_CLIENT_SECRET` (24+ random characters) in `.env` and in Render, and redeploy. In Gemini enter the server URL `https://<service>.onrender.com/mcp`, that client ID and secret, then sign in on the page that opens. `OAUTH_REDIRECT_URIS` is optional: it is a comma-separated list of the addresses Gemini shows under "Copy redirect URI". When empty, any `https://*.google.com` address is accepted. The secret is checked on every token and refresh request. Gemini may skip PKCE; that is allowed for this one client only, because the secret proves who is asking. Changing `MCP_ACCESS_TOKEN` still revokes everything.
- **Gemini CLI**: in `~/.gemini/settings.json` add
  ```json
  { "mcpServers": { "finance": { "httpUrl": "https://<service>.onrender.com/mcp", "headers": { "Authorization": "Bearer <token>" } } } }
  ```
- **Grok / OpenAI / Anthropic APIs**: pass the URL as a remote MCP server tool with the bearer token as its authorization value.

The Oracle VM Caddy template exposes only the phone paths and `/actuator/health`; add `/mcp`, `/oauth/*` and `/.well-known/*` to its `@allowed` list if you serve the connector from there.
