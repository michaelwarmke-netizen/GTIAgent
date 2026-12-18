# Project Walkthrough: Upgrading the Research Assistant

## What This Project Does

This application is an AI-assisted research tool built for teams evaluating technology for U.S. government customers. When someone asks about a technology area—say, *underwater drones for harbor mapping*—the assistant looks up public government records (research grants, patents, and past contracts) and produces a structured report called a **Dossier**. That report gives an overall recommendation: **build** a product ourselves (there is demand, but no one has delivered a real product yet), **partner** with a promising small company (they have strong patents and early traction), or **buy** from an established vendor (mature solutions already exist).

Previously, the assistant could only look at structured public databases. The ten tickets below upgrade it into a dependable, production-ready system across four areas:

- **Reading & Searching Your Own Documents (Tickets 1–4):** Adds a local document library that starts with plain text and Markdown, expands to everyday formats (PDFs, Office files, web pages, spreadsheets, and scanned documents), lets you compare splitting settings and sync folders, and brings those documents into reports with verified quotes.
- **Reliability & Error Handling (Tickets 5–6):** Replaces fragile one-shot calls with automatic retries, a backup AI model, single-layer protection on outside data services, and honest, clear error messages when something truly fails.
- **Memory & Size Management (Ticket 7):** Summarizes older parts of long chats and trims low-priority details when a single request gets too large, so the assistant stays fast, affordable, and never drops critical facts.
- **Testing, Quality Grading & Automation (Tickets 8–10):** Adds a full offline end-to-end test, a quick pass/fail smoke test, a 24-case graded scorecard, and a free, local-first automated build pipeline that runs them all in order.

### Table of Contents

1. [Teaching the Assistant to Read Simple Text Files](#1-teaching-the-assistant-to-read-simple-text-files)
2. [Supporting Everyday File Types (Including Scanned PDFs)](#2-supporting-everyday-file-types-including-scanned-pdfs)
3. [Comparing Ways of Splitting Files & Keeping Folders in Sync](#3-comparing-ways-of-splitting-files--keeping-folders-in-sync)
4. [Searching Uploaded Documents & Double-Checking Quotes](#4-searching-uploaded-documents--double-checking-quotes)
5. [Making AI Model Calls Reliable (Retries, Backup Model & Clear Errors)](#5-making-ai-model-calls-reliable-retries-backup-model--clear-errors)
6. [Protecting the Other Outside Connections (Without Double-Retrying)](#6-protecting-the-other-outside-connections-without-double-retrying)
7. [Managing Memory & Prompt Size in Two Layers](#7-managing-memory--prompt-size-in-two-layers)
8. [Testing the Whole System End to End (Offline)](#8-testing-the-whole-system-end-to-end-offline)
9. [Automated Quality Checks: Quick Smoke Test & Full Scorecard](#9-automated-quality-checks-quick-smoke-test--full-scorecard)
10. [A Free, Local-First Automated Build Pipeline](#10-a-free-local-first-automated-build-pipeline)

---

## 1. Teaching the Assistant to Read Simple Text Files

Before tackling complicated file formats, this ticket builds a small, working version of a document library that stores plain text and Markdown notes inside the app's existing local database without disturbing any of the government grant records already there. Instead of dumping an entire file in as one giant block, the app splits each file into bite-sized pieces (keeping Markdown headings paired with their sections) and saves a numerical "fingerprint" of each piece so the assistant can later search by meaning, not just exact words. The system is smart about avoiding wasted work: if you re-add a file that hasn't changed, it skips it completely, and if you edit just one paragraph, it only updates and re-processes that single paragraph. All of the heavy file-reading tools live only in the offline import tool, keeping the live app small and fast.

**Examples:**
- *Skipping unchanged files:* An analyst imports a folder of 20 field-note files on Monday. Running the exact same import on Tuesday after adding one new note skips the first 20 files immediately and only processes the new one.
- *Updating a single edit:* If someone fixes a sentence at the bottom of a three-page memo and re-imports it, the app leaves the first two pages untouched and only refreshes the edited section—saving both time and AI processing fees.

**Why this matters:** This proves the core document-storage design works end to end on simple files first, making sure we don't waste money re-processing unchanged work or bloat the live app before adding harder formats.

---

## 2. Supporting Everyday File Types (Including Scanned PDFs)

Real research folders are messy—people work with PDFs, Word documents, PowerPoint decks, Excel spreadsheets, web pages, and data files, not just plain text. This ticket expands the importer to handle all of those formats using trusted, off-the-shelf reading tools rather than fragile custom code. It checks what is actually *inside* each file (not just the file extension) so a misnamed file is still read properly, and it picks a sensible splitting style for each format—for example, keeping sentences intact in PDFs and keeping spreadsheet rows on their own lines. If a PDF is a scanned image of a paper document with no selectable text, the app automatically reads the text out of the image (using a local text-recognition tool when available, with an option to turn it off, and a friendly warning if that tool isn't installed). It also guards against dangerous XML tricks, enforces a size limit, and isolates broken or empty files so one bad file never crashes a whole batch.

**Examples:**
- *Reading a scanned handout:* A user drops a photo-scanned PDF from a trade show alongside a normal Word memo and an Excel sheet. The app reads the image text out of the scan, extracts the text from the memo, and turns each spreadsheet row into a clean, readable line.
- *Handling a bad file safely:* If a folder contains 10 valid PDFs plus one empty file and one corrupted download, the app indexes all 10 good files and simply flags the two bad ones with clear error messages explaining what went wrong.

**Why this matters:** A research assistant is only as useful as the material you can feed it. This turns the prototype from Ticket 1 into a safe, practical tool that handles the mixed documents teams actually have.

---

## 3. Comparing Ways of Splitting Files & Keeping Folders in Sync

When building a document search system, how you slice up a document affects how well the assistant finds answers later—and folders change constantly as people add, edit, or delete files. This ticket adds three practical management features. First, you can re-import a file using a different splitting setting (for instance, shorter chunks or splitting by sentence) and keep both versions side by side to compare them without overwriting the original. Second, you can remove a single document completely—or remove just one experimental version of it while keeping the rest. Third, you can sync an entire folder so the database automatically picks up new files, updates edited ones, skips untouched ones, and removes files that were deleted from that folder (without accidentally deleting files you added manually from somewhere else). Whenever files are deleted, any leftover search fingerprints that nothing else uses are cleaned up automatically.

**Examples:**
- *Testing a new setting safely:* A team wants to see whether splitting PDFs into smaller pieces gives better search answers. They run the new setting alongside the old one, compare results, and delete the experiment afterward—leaving the original index intact.
- *Syncing a shared folder:* After deleting an outdated briefing and dropping two new ones into a team folder, running a single sync removes the outdated briefing, adds the two new ones, skips everything unchanged, and leaves a personal note imported from the user's Desktop completely alone.

**Why this matters:** This lets teams experiment with search quality and keep their knowledge base up to date over time without ever having to wipe the database and start over from scratch.

---

## 4. Searching Uploaded Documents & Double-Checking Quotes

Having documents stored in a database only helps if the assistant actually uses them when writing a report—and doesn't invent fake quotes from them. This ticket wires document search directly into the assistant's research step, running it at the same time as the patent and contract lookups so it doesn't slow things down. Search combines meaning-based matching with keyword matching, and only looks at one active version of each document so experimental side-by-side copies never cause duplicate results. Importantly, these uploaded notes are strictly for background context: they can never alter the report's objective **build / partner / buy** scores or recommendations. To prevent the AI from making things up, the system pulls every real dollar amount, contract number, and patent number out of the retrieved document snippets and adds them to a checklist; the assistant is allowed to cite them with a document tag (like `[DOC:...]`), while any made-up tag or unverified number is caught and rejected.

**Examples:**
- *Verified quote gets through:* If an uploaded field note says *"HarborTech completed a $2.4M trial under contract W911NF-26-C-0042,"* the assistant can quote both that contract and dollar figure alongside the document's tag, and the built-in fact-checker approves it.
- *Made-up claim gets blocked:* If the AI invents a fake `$9.9M` figure, cites a document ID that doesn't exist, or falsely labels a number from a private memo as an official government grant, the fact-checker rejects the draft and forces a rewrite.

**Why this matters:** This delivers the core payoff of document upload—richer, more grounded reports—while preserving the strict trustworthiness of the tool's recommendations and citations.

---

## 5. Making AI Model Calls Reliable (Retries, Backup Model & Clear Errors)

Cloud AI services occasionally hiccup, get overloaded, or time out. This ticket replaces fragile, one-shot AI calls with a single, disciplined retry system across every place the app talks to an AI model (understanding the user's question, writing the report, and interpreting follow-up feedback). Hidden retries inside the vendor's library are turned off so retries don't quietly pile up on top of each other. When a temporary glitch happens—like a brief rate limit or server overload—the app waits a short, growing amount of time (with a tiny bit of randomness so requests don't all collide at once) and tries again. If the main AI model still won't respond, the app automatically switches to a backup model (`gemini-2.5-flash` by default) and logs the switch. By contrast, permanent errors—like a wrong password/API key or a blocked unsafe request—fail immediately with zero retries. If everything fails, the user sees a clear, prominent error message (with any secret keys scrubbed out) instead of the app quietly substituting a generic fallback report.

**Examples:**
- *Surviving an outage automatically:* The main AI model returns "temporarily overloaded" three times in a row while drafting a report. Behind the scenes, the app logs a failover event, switches to the backup model, and delivers the finished report without the user having to do anything.
- *Failing honestly on a bad key:* If an API key expires, the app doesn't waste time retrying or pretend everything is fine. It stops right away, logs the failure, hides the secret key text, and shows a clear message explaining that the AI service rejected the request.

**Why this matters:** Production AI apps cannot crumble on the first network hiccup—and when they genuinely cannot finish a task, they should say so honestly instead of silently hiding the problem.

---

## 6. Protecting the Other Outside Connections (Without Double-Retrying)

The AI writer isn't the only outside service this app calls; it also talks to an indexing service (to turn text into searchable fingerprints), a patent server, and a government spending website. This ticket applies the same calm, bounded retry discipline to all of those connections. For text fingerprints, temporary glitches are retried—but there is **no** backup model, because fingerprints from two different models can't be compared accurately (like measuring one item in inches and another in centimeters). If that service stays down, file imports fail cleanly instead of saving garbled data, while live searches fall back gracefully to regular keyword search with a warning. For external data lookups, retries happen in **exactly one layer** per path so a network wrapper and a tool wrapper don't multiply retries together (for example, 3 × 3 = 9 retries) and stall the app.

**Examples:**
- *Search stays useful during a partial outage:* If the meaning-based search service goes down while a user asks about *"maritime sonar,"* the app logs a warning and smoothly falls back to keyword search so the user still gets relevant matches.
- *No runaway retry storms:* When the government spending website is briefly unavailable, the network layer tries up to three times and stops; the tool layer above it does not pile another round of retries on top.

**Why this matters:** A chain is only as strong as its weakest link. Keeping every external connection bounded and graceful prevents one slow service from freezing the whole assistant.

---

## 7. Managing Memory & Prompt Size in Two Layers

AI models have a strict limit on how much text they can read at once, and feeding them huge walls of text makes them slower, pricier, and less accurate. This ticket keeps memory under control at two levels. At the **conversation level**, once a chat session grows past a set size, the app summarizes older messages into a short recap (using an AI model in live mode, or a free rule-based summary in offline mode) and only passes that recap plus the most recent handful of turns (default 3) into follow-up questions. At the **single-request level**, before asking the AI to write a report, a strict "budgeter" estimates the size locally and trims optional material in priority order if it is too long: it **never** drops the core rules, the user's question, the verified fact-check list, or error feedback; if still over budget, it drops the lowest-scoring document snippets first, and then shrinks lower-ranked companies (ranks 11–25) into one-line summaries. Every trimming decision is logged so you can see exactly what was kept or dropped.

**Examples:**
- *Keeping the most important facts when space is tight:* If a search pulls back 14 companies and several long uploaded documents, the budgeter trims the least relevant document snippets first and compresses companies 11–14 to one line each—while keeping the top 10 companies and every single verified citation completely intact.
- *Staying focused in a long chat:* By the seventh question in a conversation, the assistant receives a crisp summary of the early discussion plus only the last three exchanges, keeping follow-up answers accurate without re-reading the entire transcript.

**Why this matters:** This prevents the assistant from crashing, slowing to a crawl, or running up unexpected bills during long investigations or document-heavy reports, while making every trade-off transparent and auditable.

---

## 8. Testing the Whole System End to End (Offline)

Small unit tests check individual building blocks in isolation, but bugs often hide in the seams between parts—like database locks, login tokens, or how two components pass data to each other. This ticket adds a single command (`./gradlew integrationTest`) that runs the **entire real application stack** from start to finish on a local machine, completely offline and without needing any real API keys. It imports real sample files into a real temporary database, runs real searches, launches a real local patent server protected by a login token, connects to it over HTTP, checks the app's own health-check endpoint, and runs the real workflow—only swapping out the paid AI model and external web responses with lightweight stand-ins.

**Examples:**
- *Full dry run before shipping:* One command verifies that a newly imported Markdown note can be searched, cited accurately in a finished report alongside patents fetched from the local patent server, and then cleanly removed so the next run no longer sees it.
- *Health-check verification:* The test starts the real API server and confirms its `/healthz` check reports `"ok"` (healthy) when the database is present, and `"degraded"` (HTTP 503) when the database file is missing.

**Why this matters:** It gives a high-confidence, repeatable safety net that catches real integration bugs in seconds—without spending money on live AI calls or risking flaky internet connections.

---

## 9. Automated Quality Checks: Quick Smoke Test & Full Scorecard

Knowing the code doesn't crash isn't enough for an AI system—you also want to know whether its *answers* are actually good, and whether a change quietly made them worse. This ticket adds two offline evaluation suites, kept separate from regular unit tests. The first is a **smoke test** (`./gradlew smokeEval`): 5 fast, must-pass checks covering the most critical behaviors (a normal recommendation, refusing a prompt-injection attack, catching repeated fake citations, handling a missing data source, and grounding quotes in an uploaded document). If even one fails, the check fails. The second is a **full evaluation** (`./gradlew fullEval`): 24 test cases scored across 7 weighted categories (recommendation accuracy, company classification, citation honesty, workflow steps, document search quality, refusal accuracy, and error handling). It prints a clean summary and writes both a readable Markdown report and a machine-readable JSON scorecard. By default it is informational so teams can track quality over time, and you can optionally pass a minimum passing grade (like 90%) to make it fail if quality drops.

**Examples:**
- *Catching a glaring bug immediately:* If someone accidentally breaks the prompt-injection blocker, the 5-case smoke test fails in a couple of seconds and stops the bad change from moving forward.
- *Tracking overall quality over time:* Running the full evaluation produces a scorecard showing an overall grade (currently `24/24 passed | 100.00%`) broken down by each of the 7 categories, making it easy to spot if improving search accidentally hurt citation accuracy.

**Why this matters:** It turns "the AI seems to work" into measurable, repeatable evidence—giving evaluators and maintainers a clear, zero-cost way to grade quality on every change.

---

## 10. A Free, Local-First Automated Build Pipeline

Even the best tests only help if they are run consistently. This ticket adds a Google Cloud Build configuration (`cloudbuild.yaml`) that ties every check together in order: unit tests (including the rule that keeps every main source file at or under 200 lines), the full-stack integration suite, the quick smoke test, and building the deployable container image. It also fixes a subtle packaging issue so the container builds cleanly on a fresh checkout where the large local database file isn't stored in Git. Most importantly, it is **safe and free by default**: every step that costs money or changes anything in the cloud—running the full or live AI evals, uploading the container image, or deploying to Google Cloud Run—is turned **off** unless someone explicitly opts in. No passwords, keys, or personal cloud project IDs are hardcoded anywhere, and the `README.md` explains how to run the exact same checks locally.

**Examples:**
- *Default behavior (safe and $0):* Triggering the pipeline with no extra flags runs all automated offline checks and verifies the container builds, then stops—nothing is uploaded or deployed to the cloud.
- *Opting in to deploy:* When a team is actually ready to release a new version, they explicitly pass flags like `_PUSH_IMAGE=true` and `_DEPLOY_CLOUD_RUN=true` along with a version tag, and the pipeline publishes and deploys the image using the existing Cloud Run setup.

**Why this matters:** It wraps the entire project in a professional, automated release process that enforces every quality gate from Tickets 1–9 while guaranteeing zero surprise cloud bills during development and review.

---

*Note: This walkthrough maps each ticket to the four main themes of the issue tracker and [plan.md](../plan.md), since this conversation started directly from the issue tracker. If you paste your original assignment outline or rubric, I can align the **Why this matters** sentences directly to your exact headings.*
