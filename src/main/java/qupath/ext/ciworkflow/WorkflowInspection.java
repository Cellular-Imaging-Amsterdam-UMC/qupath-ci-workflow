package qupath.ext.ciworkflow;

import com.google.gson.*;
import java.util.*;
import static qupath.ext.ciworkflow.Workflow.*;

/** A bounded, display-only view. Never send script bodies or credentials to WebKit. */
final class WorkflowInspection {
    static JsonObject describe(Step step){
        var info=new JsonObject();
        step.adapterSettings().entrySet().stream().filter(e->!e.getKey().startsWith("_")).limit(48)
                .forEach(e->describe(info,e.getKey(),e.getValue(),0));
        return info;
    }
    private static void describe(JsonObject info,String key,JsonElement value,int depth){
        if(value==null||value.isJsonNull()||info.size()>=48)return;
        var lower=key.toLowerCase(Locale.ROOT);
        if(lower.matches(".*(token|password|credential|secret|auth|cookie|apikey|url|targeturl).*"))return;
        if(key.equals("script") || key.equals("projectImages") || key.equals("wells"))return;
        if(value instanceof JsonObject o){
            if(depth>2)return;
            for(var item:o.entrySet())describe(info,key+" · "+item.getKey(),item.getValue(),depth+1);
            return;
        }
        String text;
        if(value instanceof JsonArray values){
            if(values.isEmpty())return;
            if (key.equals("distances")) {
                int i = 0;
                for (var entry : values) {
                    if (info.size() >= 48 || !entry.isJsonObject()) break;
                    String prefix = "Distance " + (++i) + " · ";
                    var rule = entry.getAsJsonObject();
                    for (String field : List.of("measurementName","mode","objectType","sourceClass","targetClass"))
                        describe(info, prefix + field, rule.get(field), depth + 1);
                }
                return;
            }
            var parts=new ArrayList<String>();
            for(var v:values){
                if(parts.size()==8){parts.add("+"+(values.size()-8));break;}
                if(v.isJsonPrimitive())parts.add(v.getAsString());
                else if(v instanceof JsonObject obj && obj.has("title") && obj.get("title").isJsonPrimitive())
                    parts.add(obj.get("title").getAsString());
                else {parts.clear();parts.add(values.size()+" items");break;}
            }
            text=String.join(", ",parts);
        }else text=value.getAsString();
        if(text.isBlank()||text.contains("://"))return;
        if(text.contains("/") || text.contains("\\")) text=text.substring(Math.max(text.lastIndexOf('/'),text.lastIndexOf('\\'))+1);
        String label=key.replaceAll("([a-z])([A-Z])","$1 $2").replace('_',' ');
        if(label.isBlank())return;
        info.addProperty(Character.toUpperCase(label.charAt(0))+label.substring(1),
                text.length()>128?text.substring(0,125)+"…":text);
    }
    private WorkflowInspection(){}
}