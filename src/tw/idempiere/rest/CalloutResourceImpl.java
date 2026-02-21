package tw.idempiere.rest;

import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.logging.Level;

import javax.ws.rs.Consumes;
import javax.ws.rs.POST;
import javax.ws.rs.Path;
import javax.ws.rs.PathParam;
import javax.ws.rs.Produces;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;
import javax.ws.rs.core.Response.Status;

import org.compiere.model.GridField;
import org.compiere.model.GridTab;
import org.compiere.model.GridWindow;
import org.compiere.model.MQuery;
import org.compiere.model.MRole;
import org.compiere.model.MWindow;
import org.compiere.model.Query;
import org.compiere.util.CLogger;
import org.compiere.util.Env;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.trekglobal.idempiere.rest.api.json.IGridTabSerializer;
import com.trekglobal.idempiere.rest.api.json.TypeConverterUtils;

/**
 * REST endpoint for field-level callout execution.
 * Fires iDempiere callouts without saving the record.
 */
@Path("v1/callout")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
public class CalloutResourceImpl {

    private static final CLogger log = CLogger.getCLogger(CalloutResourceImpl.class);

    @POST
    @Path("{windowSlug}/{tabSlug}")
    public Response fireCallout(
            @PathParam("windowSlug") String windowSlug,
            @PathParam("tabSlug") String tabSlug,
            String jsonText) {

        Properties ctx = Env.getCtx();

        try {
            // 1. Parse request body
            JsonObject request = JsonParser.parseString(jsonText).getAsJsonObject();
            String columnName = request.get("columnName").getAsString();
            JsonElement valueElement = request.get("value");
            JsonObject record = request.has("record") ? request.getAsJsonObject("record") : new JsonObject();
            int recordId = request.has("recordId") ? request.get("recordId").getAsInt() : 0;

            // 2. Resolve window from slug
            MRole role = MRole.getDefault();
            Query query = new Query(ctx, MWindow.Table_Name, "slugify(name)=?", null);
            query.setApplyAccessFilter(true).setOnlyActiveRecords(true);
            query.setParameters(windowSlug);
            MWindow window = query.first();
            if (window == null) {
                return Response.status(Status.NOT_FOUND)
                    .entity("{\"error\":\"Window not found: " + windowSlug + "\"}")
                    .build();
            }
            if (role.getWindowAccess(window.getAD_Window_ID()) == null) {
                return Response.status(Status.FORBIDDEN)
                    .entity("{\"error\":\"Access denied for window: " + windowSlug + "\"}")
                    .build();
            }

            // 3. Create GridWindow and find target tab
            GridWindow gridWindow = GridWindow.get(ctx, 1, window.getAD_Window_ID());
            GridTab targetTab = null;
            int targetTabIndex = -1;

            for (int i = 0; i < gridWindow.getTabCount(); i++) {
                GridTab gridTab = gridWindow.getTab(i);
                if (TypeConverterUtils.slugify(gridTab.getName()).equals(tabSlug)) {
                    targetTab = gridTab;
                    targetTabIndex = i;
                    break;
                }
            }
            if (targetTab == null) {
                // Fallback: try header tab (tabLevel==0)
                for (int i = 0; i < gridWindow.getTabCount(); i++) {
                    GridTab gridTab = gridWindow.getTab(i);
                    if (gridTab.getTabLevel() == 0) {
                        targetTab = gridTab;
                        targetTabIndex = i;
                        break;
                    }
                }
            }
            if (targetTab == null) {
                return Response.status(Status.NOT_FOUND)
                    .entity("{\"error\":\"Tab not found: " + tabSlug + "\"}")
                    .build();
            }

            // 4. Initialize the tab
            if (!gridWindow.isTabInitialized(targetTabIndex)) {
                gridWindow.initTab(targetTabIndex);
            }

            // 5. Load existing record or create new
            if (recordId > 0) {
                MQuery gridTabQuery = new MQuery(targetTab.getTableName());
                gridTabQuery.addRestriction(targetTab.getTableModel().getKeyColumnName(), "=", recordId);
                targetTab.setQuery(gridTabQuery);
                targetTab.query(false);
            } else {
                MQuery emptyQuery = new MQuery("");
                emptyQuery.addRestriction("1=2");
                emptyQuery.setRecordCount(0);
                targetTab.setQuery(emptyQuery);
                targetTab.query(false);
                targetTab.dataNew(false);
            }

            // 6. Set all record fields EXCEPT the trigger column
            GridField triggerField = null;
            for (int i = 0; i < targetTab.getFieldCount(); i++) {
                GridField gf = targetTab.getField(i);
                String colName = gf.getColumnName();
                if (colName.equals(columnName)) {
                    triggerField = gf;
                    continue;
                }
                if (record.has(colName)) {
                    JsonElement je = record.get(colName);
                    Object val = TypeConverterUtils.fromJsonValue(gf, je);
                    if (val != null) {
                        targetTab.setValue(gf, val);
                    }
                }
            }

            if (triggerField == null) {
                return Response.status(Status.BAD_REQUEST)
                    .entity("{\"error\":\"Column not found in tab: " + columnName + "\"}")
                    .build();
            }

            // 7. Snapshot all field values BEFORE the trigger
            Map<String, Object> beforeValues = new HashMap<>();
            for (int i = 0; i < targetTab.getFieldCount(); i++) {
                GridField gf = targetTab.getField(i);
                beforeValues.put(gf.getColumnName(), gf.getValue());
            }

            // 8. Set the trigger column — fires the callout
            Object triggerValue = TypeConverterUtils.fromJsonValue(triggerField, valueElement);
            targetTab.setValue(triggerField, triggerValue);
            targetTab.processFieldChange(triggerField);

            // 9. Compare before/after and collect changed fields
            JsonObject changedFields = new JsonObject();
            for (int i = 0; i < targetTab.getFieldCount(); i++) {
                GridField gf = targetTab.getField(i);
                String colName = gf.getColumnName();
                if (colName.equals(columnName))
                    continue;

                Object afterVal = gf.getValue();
                Object beforeVal = beforeValues.get(colName);

                boolean changed = false;
                if (beforeVal == null && afterVal != null) changed = true;
                else if (beforeVal != null && afterVal == null) changed = true;
                else if (beforeVal != null && !beforeVal.equals(afterVal)) changed = true;

                if (changed) {
                    Object jsonValue = TypeConverterUtils.toJsonValue(gf, afterVal);
                    if (jsonValue == null) {
                        changedFields.add(colName, com.google.gson.JsonNull.INSTANCE);
                    } else if (jsonValue instanceof Number) {
                        changedFields.addProperty(colName, (Number) jsonValue);
                    } else if (jsonValue instanceof Boolean) {
                        changedFields.addProperty(colName, (Boolean) jsonValue);
                    } else if (jsonValue instanceof String) {
                        changedFields.addProperty(colName, (String) jsonValue);
                    } else if (jsonValue instanceof JsonElement) {
                        changedFields.add(colName, (JsonElement) jsonValue);
                    } else {
                        changedFields.addProperty(colName, jsonValue.toString());
                    }
                }
            }

            // 10. Discard — do NOT save
            targetTab.dataIgnore();

            // 11. Build response
            JsonObject response = new JsonObject();
            response.add("changedFields", changedFields);
            return Response.ok(response.toString()).build();

        } catch (Exception e) {
            log.log(Level.SEVERE, "Callout error", e);
            JsonObject error = new JsonObject();
            error.addProperty("error", e.getMessage() != null ? e.getMessage() : e.toString());
            return Response.status(Status.INTERNAL_SERVER_ERROR)
                .entity(error.toString())
                .build();
        }
    }
}
