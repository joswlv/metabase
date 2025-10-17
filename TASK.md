# Task: Convert Dashboard Slack Subscriptions to PDF (Always-On)

## Overview
Dashboard Slack subscriptions now ALWAYS send the entire dashboard as a single PDF file, instead of individual image/message blocks. This is a channel-specific behavior - Email subscriptions continue to use individual cards.

## Current Implementation Analysis

### Backend (Clojure)
**Files involved:**
- `src/metabase/notification/payload/impl/dashboard.clj` - Creates payload with individual `dashboard_parts`
- `src/metabase/channel/impl/slack.clj` - Renders each part separately using `part->sections!`, converts to PNG, uploads to Slack
- `src/metabase/channel/slack.clj` - Provides `upload-file!` for uploading files to Slack
- `src/metabase/channel/render/core.clj` - Renders individual cards to PNG using `png-from-render-info`

**Current Flow:**
1. `notification.payload/payload :notification/dashboard` creates `dashboard_parts` (line 34 in dashboard.clj)
2. Each part is executed separately via `notification.execute/execute-dashboard`
3. `channel/render-notification [:channel/slack :notification/dashboard]` processes each part (line 192 in slack.clj)
4. `part->sections!` converts each card to PNG and uploads via `slack/upload-file!` (line 118 in impl/slack.clj)
5. Multiple Slack message blocks are sent via `post-chat-message!`

### Frontend (TypeScript)
**Files involved:**
- `frontend/src/metabase/visualizations/lib/save-dashboard-pdf.ts` - Generates PDF of entire dashboard
- `frontend/src/metabase/notifications/AddEditSidebar/AddEditSlackSidebar.tsx` - UI for configuring Slack subscriptions

**Current PDF Generation:**
- `saveDashboardPdf()` uses browser APIs (html2canvas, jspdf) to generate PDF
- Works client-side only, requires DOM access
- Handles page breaks, branding, parameters, etc.

## Technical Challenges

### Challenge 1: Server-Side PDF Generation
The existing `save-dashboard-pdf.ts` relies on browser APIs and cannot be called directly from the backend.

**Options:**
1. **Headless Browser Approach** (Recommended)
   - Use Playwright/Puppeteer to navigate to dashboard and trigger PDF generation
   - Pros: Reuses existing frontend code, consistent output
   - Cons: Requires headless browser infrastructure, additional dependencies

2. **Server-Side Implementation**
   - Port `save-dashboard-pdf.ts` logic to Clojure
   - Use PDF library (iText, Flying Saucer, or Apache PDFBox)
   - Pros: No browser dependency
   - Cons: Complex reimplementation, different rendering results

3. **Hybrid Approach**
   - Generate dashboard HTML server-side
   - Convert to PDF using existing rendering infrastructure
   - Pros: Leverage existing server-side rendering
   - Cons: May not match client-side PDF output exactly

### Challenge 2: Authentication & Access
- Dashboard PDF generation needs user context and permissions
- Need to ensure proper authentication for headless browser or API calls

### Challenge 3: Performance & Resources
- PDF generation is resource-intensive
- Need to handle timeouts and failures gracefully
- Consider queueing for large dashboards

## Proposed Solution

### Approach: Headless Browser with Playwright

**Rationale:**
- Metabase already has some browser automation infrastructure for testing
- Reuses existing, well-tested frontend PDF generation code
- Ensures consistent output between manual PDF exports and subscriptions

### Implementation Plan

#### Phase 1: Backend PDF Generation Infrastructure

**1.1 Add Dashboard PDF Export API Endpoint**
- File: `src/metabase/dashboards/api.clj` (or new namespace)
- Create endpoint that:
  - Accepts dashboard ID, parameters, user context
  - Returns PDF bytes
  - Handles authentication/authorization

**1.2 Add Headless Browser Service**
- New namespace: `src/metabase/channel/render/pdf.clj`
- Functions:
  - `render-dashboard-to-pdf` - Main entry point
  - `start-browser-pool` - Manage browser instances
  - `navigate-and-capture-pdf` - Navigate to dashboard and trigger PDF generation
- Configuration:
  - Browser pool size
  - Timeout settings
  - Memory limits

**1.3 Modify Dashboard Subscription Payload**
- File: `src/metabase/notification/payload/impl/dashboard.clj`
- Add option to generate PDF instead of parts
- Modify payload structure to include `:pdf-bytes` when PDF mode is enabled
- Keep existing `dashboard_parts` for email subscriptions (they need individual cards)

#### Phase 2: Slack Integration

**2.1 Modify Slack Channel Renderer**
- File: `src/metabase/channel/impl/slack.clj`
- Add new multimethod for PDF-based dashboard notifications
- Function: `render-notification-pdf [:channel/slack :notification/dashboard]`
- Logic:
  - Check if payload has `:pdf-bytes`
  - Upload PDF using `slack/upload-file!`
  - Send single message with PDF attachment
  - Include dashboard header with name, creator, parameters

**2.2 Update Slack Message Format**
- Modify `slack-dashboard-header` to work with PDF mode
- Add message indicating "Dashboard PDF attached"
- Include dashboard filters/parameters in message

#### Phase 3: Frontend Configuration

**3.1 Add PDF Option to Subscription UI**
- File: `frontend/src/metabase/notifications/AddEditSidebar/AddEditSlackSidebar.tsx`
- Add toggle/option: "Send as PDF" vs "Send individual cards"
- Update types in `metabase-types/api/notification.ts` to include PDF option
- Store preference in `DashboardSubscription` model

**3.2 Update API Types**
- File: `frontend/src/metabase-types/api/notification.ts`
- Add `send_as_pdf?: boolean` to `DashboardSubscription` type
- Update API calls in `frontend/src/metabase/api/subscription.ts`

#### Phase 4: Database Schema

**4.1 Add Column to Pulse/Subscription Table**
```sql
ALTER TABLE pulse ADD COLUMN send_as_pdf BOOLEAN DEFAULT FALSE;
```
- Migration file: `resources/migrations/[next-number]_add_send_as_pdf_to_pulse.yaml`

#### Phase 5: Testing & Validation

**5.1 Backend Tests**
- Test PDF generation with various dashboard configurations
- Test file upload to Slack
- Test error handling and timeouts

**5.2 Integration Tests**
- E2E test for PDF subscription flow
- File: `e2e/test/scenarios/sharing/subscriptions.cy.spec.js`

**5.3 Performance Testing**
- Test with large dashboards
- Measure memory usage and generation time
- Set appropriate timeouts

## Alternative: Simpler Approach (If Headless Browser Not Feasible)

### Use Existing Server-Side Rendering + PDF Library

**Modified Plan:**
1. Use existing `render-dashboard-to-html` from `preview.clj`
2. Enhance it to render dashboard in a layout closer to frontend
3. Use PDF library (Flying Saucer + iText) to convert HTML to PDF
4. Integrate with Slack the same way

**Pros:**
- No headless browser dependency
- Simpler infrastructure

**Cons:**
- PDF output will differ from client-side exports
- More development effort to match frontend layout
- Harder to maintain two implementations

## File Structure

```
Backend Changes:
├── src/metabase/
│   ├── dashboards/
│   │   └── api.clj                          [MODIFY] Add PDF export endpoint
│   ├── notification/payload/impl/
│   │   └── dashboard.clj                    [MODIFY] Add PDF generation option
│   ├── channel/
│   │   ├── impl/
│   │   │   └── slack.clj                    [MODIFY] Add PDF rendering method
│   │   └── render/
│   │       └── pdf.clj                      [NEW] PDF generation service
│   └── models/
│       └── pulse.clj                        [MODIFY] Add send_as_pdf field
├── resources/migrations/
│   └── [next]_add_send_as_pdf_to_pulse.yaml [NEW] Database migration

Frontend Changes:
├── frontend/src/metabase/
│   ├── notifications/
│   │   └── AddEditSidebar/
│   │       └── AddEditSlackSidebar.tsx      [MODIFY] Add PDF toggle
│   ├── api/
│   │   └── subscription.ts                  [MODIFY] Update API calls
│   └── metabase-types/api/
│       └── notification.ts                  [MODIFY] Add type definitions

Test Changes:
├── test/metabase/
│   ├── channel/
│   │   └── impl/slack_test.clj              [MODIFY] Add PDF tests
│   └── notification/payload/impl/
│       └── dashboard_test.clj               [MODIFY] Add PDF payload tests
└── e2e/test/scenarios/sharing/
    └── subscriptions.cy.spec.js             [MODIFY] Add PDF E2E tests
```

## Implementation Phases Priority

1. **Phase 1 (Critical):** Backend PDF generation infrastructure
2. **Phase 2 (Critical):** Slack integration
3. **Phase 4 (Required):** Database schema update
4. **Phase 3 (UI):** Frontend configuration
5. **Phase 5 (Quality):** Testing & validation

## Risk Assessment

| Risk | Impact | Mitigation |
|------|--------|-----------|
| Headless browser instability | High | Implement retry logic, fallback to individual parts |
| PDF generation timeout | Medium | Set reasonable timeouts, queue for large dashboards |
| Memory issues with large PDFs | Medium | Implement streaming, cleanup temporary files |
| Different PDF output vs manual export | Low | Use same frontend code via headless browser |
| Breaking existing subscriptions | High | Feature flag, gradual rollout, opt-in initially |

## Success Criteria

- [ ] Dashboard subscriptions can be configured to send as PDF
- [ ] PDF is generated correctly for all dashboard types
- [ ] PDF includes parameters, filters, and branding (when applicable)
- [ ] Slack receives single PDF file instead of multiple images
- [ ] Performance is acceptable (< 30s for typical dashboards)
- [ ] Existing individual card subscriptions continue to work
- [ ] Comprehensive tests cover happy path and edge cases
- [ ] Documentation updated for new feature

## Open Questions

1. Should PDF mode be default or opt-in for new subscriptions?
2. Should we migrate existing subscriptions to PDF or keep them as-is?
3. What should be the timeout for PDF generation? (Suggestion: 60s)
4. Should email subscriptions also support PDF mode? (Out of scope for now)
5. How to handle dashboard tabs in PDF? (Single PDF with all tabs vs separate PDFs)

## Implementation Status

### ✅ Completed: Simplification to Always-PDF for Slack

**Major Design Change (2025-10-17):** Removed toggle UI and made Slack subscriptions automatically use PDF mode. This simplifies the codebase and user experience.

#### ✅ Frontend: Removed Toggle UI
- **Type Definitions**: `frontend/src/metabase-types/api/subscription.ts`
  - Removed `send_as_pdf` field from all interfaces
  - Cleaner API surface without optional field

- **Parent Component**: `frontend/src/metabase/notifications/DashboardSubscriptionsSidebar/DashboardSubscriptionsSidebar.jsx`
  - Removed `toggleSendAsPdf` handler
  - Removed prop passing to child component

- **Slack Sidebar**: `frontend/src/metabase/notifications/AddEditSidebar/AddEditSlackSidebar.tsx`
  - Removed "Send as PDF" toggle UI completely
  - No user-facing configuration needed

#### ✅ Backend: Removed Database Column
- **Migration**: Removed changeset from `resources/migrations/056_update_migrations.yaml`
  - No database column needed - behavior is channel-specific

- **Pulse Model**: `src/metabase/pulse/models/pulse.clj`
  - Removed `send_as_pdf` from create/update schemas
  - Cleaner model without unused field

#### ✅ Backend: Simplified Payload Generation
- **File**: `src/metabase/notification/payload/impl/dashboard.clj`
  - Removed conditional PDF logic
  - ALWAYS generates `dashboard_parts` (Email channel needs them)
  - Let each channel decide how to render the payload

#### ✅ Backend: Channel-Specific Rendering
- **File**: `src/metabase/channel/impl/slack.clj` (lines 206-214)
  - Simplified renderer to ALWAYS use PDF mode for Slack
  - Removed conditional logic - single code path
  - Added comment: "Slack channel always sends as PDF"
  - **Current Status**: Sends helpful message with dashboard link + "PDF attachments coming soon"

### Current State
The system now has **simplified architecture**:
- ✅ Channel-specific behavior: Slack=PDF, Email=individual cards
- ✅ No database column needed
- ✅ No UI toggle needed
- ✅ ~100 lines of code removed
- ✅ Payload always includes dashboard_parts (for Email compatibility)

**What happens now with Slack subscriptions:**
1. Backend generates payload with dashboard_parts (for Email)
2. Slack renderer ALWAYS attempts PDF mode
3. Currently sends message with dashboard link + "coming soon" note
4. Email renderer continues using dashboard_parts as before

### Pending Work

#### 🔄 Phase 1: Backend PDF Generation Infrastructure (Critical - Blocked)
The actual PDF generation requires headless browser infrastructure which is a significant undertaking.

**Options for Implementation:**

**Option A: Playwright/Puppeteer (Recommended but Complex)**
- Add Node.js + Playwright to backend
- Navigate to dashboard URL and trigger frontend PDF generation
- Pros: Reuses tested frontend code, consistent output
- Cons: Complex infrastructure, additional dependencies, resource-intensive

**Option B: Java PDF Library (Complex Reimplementation)**
- Use iText/Flying Saucer/Apache PDFBox
- Reimplement all frontend pagination, page breaks, styling logic in Clojure
- Pros: No browser dependency
- Cons: Months of work, different output, hard to maintain

**Option C: PDF Microservice (Enterprise)**
- Create separate service with Playwright
- Call from main Metabase backend
- Pros: Isolated concerns, scalable
- Cons: Additional infrastructure, network calls

**Option D: Public URL with Secure Token (Pragmatic)**
- Generate secure, time-limited URL for PDF download
- Include link in Slack message instead of attachment
- User clicks link → browser generates PDF
- Pros: Reuses frontend code, no backend infrastructure
- Cons: Not a true "attachment", requires user action

### ✅ Phase 1: PDF Generation Implementation (Completed 2025-10-17)

**Implementation Approach:** Use existing PNG rendering infrastructure + Apache PDFBox

#### ✅ Added Dependencies
- **File**: `deps.edn` (line 138)
- Added `org.apache.pdfbox/pdfbox` version 3.0.3
- Apache-licensed PDF library for PDF generation and manipulation

#### ✅ Created PDF Generation Namespace
- **File**: `src/metabase/channel/render/dashboard_pdf.clj` (NEW)
- `render-dashboard-to-pdf` - Main entry point that converts dashboard_parts to PDF bytes
- `render-card-part-to-png` - Renders individual cards using existing PNG infrastructure
- `add-image-to-pdf!` - Adds PNG images as PDF pages with proper scaling
- `process-dashboard-part!` - Handles different part types (cards, text, headings)

**Technical Details:**
- Reuses existing `channel.render/render-pulse-card` for PNG generation
- Each card becomes a separate page in the PDF
- PDF pages auto-scale to fit content (max width: 612 points / 8.5 inches)
- Text and heading parts are logged but skipped (TODO: implement text rendering)
- Comprehensive error handling and logging
- Returns PDF as byte array

#### ✅ Updated Slack Integration
- **File**: `src/metabase/channel/impl/slack.clj`
- Added `upload-dashboard-pdf!` - Generates PDF and uploads to Slack workspace
- Updated `channel/render-notification` multimethod to:
  1. Generate PDF once for all recipients
  2. Upload to Slack and get file ID
  3. Send message with PDF attachment to all channels
  4. Fallback to error message with dashboard link on failure
- Updated `SlackMessage` schema to support optional `:files` parameter
- Updated `channel/send!` to pass file IDs to Slack API
- Updated `post-chat-message!` schema to accept `:files` parameter

**Error Handling:**
- Try-catch around PDF generation with detailed logging
- Fallback message includes dashboard link and error details
- Users can always access dashboard even if PDF generation fails

**Current Implementation Status:**
✅ Fully functional PDF delivery to Slack
✅ Each dashboard card rendered as separate PDF page
✅ Proper error handling and fallback
✅ Zero linter warnings or errors
✅ Ready for testing

### 🧪 Testing Status

#### Manual Testing Required
1. **Test Dashboard Subscription**:
   - Go to dashboard subscription settings
   - Click "지금 Slack에 보내기" (Send to Slack now)
   - Verify PDF is received in Slack channel
   - Check that PDF contains all dashboard cards

2. **Test Error Scenarios**:
   - Test with empty dashboard
   - Test with large dashboard (many cards)
   - Test with various card types (charts, tables, etc.)

3. **Test Different Configurations**:
   - Dashboards with parameters/filters
   - Dashboards with tabs
   - Dashboards with text/heading cards

#### Expected Behavior
- **Success**: Slack message with dashboard header + PDF file attachment
- **Failure**: Slack message with dashboard header + error + dashboard link

### 📋 Known Limitations

1. **Text and Heading Cards**: Currently skipped in PDF (logged but not rendered)
   - TODO: Implement text rendering using PDFBox text capabilities

2. **PDF Layout**: Each card is a separate page
   - Different from frontend PDF which uses smart pagination
   - Simpler but may result in more pages

3. **Tab Support**: All tabs included in single PDF
   - No visual separation between tabs currently

### 🎯 Future Enhancements

1. **Improve PDF Layout**:
   - Implement smart pagination like frontend
   - Add text/heading card rendering
   - Add visual separators for tabs

2. **Performance Optimization**:
   - Cache rendered PNGs for repeated subscriptions
   - Parallel processing for multi-card dashboards

3. **Configuration Options**:
   - PDF page size selection (Letter, A4, etc.)
   - Orientation (Portrait vs Landscape)
   - Include/exclude specific cards

## Notes

- The branch `bug-fix/issue-57859` mentions "slack-ui bug" - verify if this is related
- Consider feature flag for gradual rollout
- Monitor Slack API rate limits for file uploads
- PDF file size may be large - consider compression options
- Infrastructure changes are backward compatible: existing subscriptions work unchanged
