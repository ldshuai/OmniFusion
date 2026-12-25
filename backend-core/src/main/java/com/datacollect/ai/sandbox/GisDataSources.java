package com.datacollect.ai.sandbox;

import com.datacollect.auth.AuthPrincipal;
import com.datacollect.common.BusinessException;
import com.datacollect.common.CryptoService;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;

@Component
public class GisDataSources {
    private final JdbcTemplate jdbc;
    private final Environment env;
    private final CryptoService crypto;

    public GisDataSources(JdbcTemplate jdbc, Environment env, CryptoService crypto) {
        this.jdbc=jdbc;
        this.env=env;
        this.crypto=crypto;
    }

    record Ref(long id, boolean write) {}

    private static Set<Long> ids(Object input) {
        if (!(input instanceof List<?> values) || values.isEmpty()) throw new BusinessException("请选择数据源");
        Set<Long> ids=new LinkedHashSet<>();
        for (Object value:values) {
            if (!(value instanceof Integer || value instanceof Long) || ((Number)value).longValue()<1)
                throw new BusinessException("无效数据源 ID");
            ids.add(((Number)value).longValue());
        }
        return ids;
    }

    static List<Ref> references(Map<String,Object> args) {
        Set<Long> selected=args.containsKey("datasourceIds") ? ids(args.get("datasourceIds")) : Set.of();
        Set<Long> writes=args.containsKey("writeDatasourceIds") ? ids(args.get("writeDatasourceIds")) : Set.of();
        if (!selected.containsAll(writes)) throw new BusinessException("写入目标必须包含在所选数据源内");
        return selected.stream().map(id -> new Ref(id,writes.contains(id))).toList();
    }

    // A direct DSN confers the account's actual privileges. Only operator-designated,
    // database-enforced read-only accounts may be released to non-writers.
    List<Map<String,Object>> manifest(AuthPrincipal actor,List<Ref> refs) {
        List<Map<String,Object>> result=new ArrayList<>();
        for (Ref ref:refs) {
            var rows=jdbc.queryForList("""
                SELECT name,ds_type,host,port,database_name,username,password_enc,created_by
                FROM ds_datasource WHERE id=? AND status=1
                """,ref.id());
            if (rows.size()!=1) throw new BusinessException(403,"数据源不可用");
            var row=rows.get(0);
            boolean readOnly=Arrays.stream(env.getProperty("GIS_READ_ONLY_DATASOURCE_IDS","").split(","))
                    .map(String::trim).anyMatch(Long.toString(ref.id())::equals);
            if (!actor.isAdmin() && !actor.userId().equals(row.get("created_by"))
                    && !actor.hasPermission("governance.gis.datasources.all"))
                throw new BusinessException(403,"无权访问该数据源");
            if (readOnly && ref.write() || !readOnly && !actor.isAdmin()
                    && !actor.hasPermission("governance.gis.datasource.write"))
                throw new BusinessException(403,"未获写入授权，请使用已登记的只读账号");
            if (!"POSTGRESQL".equals(row.get("ds_type")))
                throw new BusinessException("GIS 直连仅支持 PostgreSQL/PostGIS");
            try {
                result.add(connection(ref,row));
            } catch (RuntimeException invalid) {
                throw new BusinessException("PostGIS 连接配置或地址映射无效");
            }
        }
        return result;
    }

    static List<Map<String,Object>> metadata(List<Map<String,Object>> sources) {
        return sources.stream().map(ds -> Map.of("id",ds.get("id"),"name",ds.get("name"),
                "dsType",ds.get("ds_type"),"write",ds.get("write"))).toList();
    }

    private static String quote(String value) {
        return "'"+value.replace("\\","\\\\").replace("'","\\'")+"'";
    }

    private static String encode(String value) {
        return URLEncoder.encode(value,StandardCharsets.UTF_8).replace("+","%20");
    }

    private Map<String,Object> connection(Ref ref,Map<String,Object> row) {
        String host=(String)row.get("host");
        int port=row.get("port")==null ? 5432 : (int)row.get("port");
        String db=(String)row.get("database_name"), user=(String)row.get("username");
        String pwd=crypto.decryptSm4((String)row.get("password_enc"));
        for (String field:List.of(host,db,user,pwd))
            if (field.isEmpty() || field.indexOf(0)>=0) throw new IllegalArgumentException();
        String key=host+":"+port;
        for (String mapping:env.getProperty("GIS_DB_ENDPOINTS","").split(",")) {
            if (mapping.isBlank()) continue;
            String[] pair=mapping.trim().split("=",2);
            if (pair.length!=2) throw new IllegalArgumentException();
            if (key.equalsIgnoreCase(pair[0].trim())) {
                URI target=URI.create("postgresql://"+pair[1].trim());
                if (target.getUserInfo()!=null || !target.getRawPath().isEmpty()
                        || target.getQuery()!=null || target.getFragment()!=null) throw new IllegalArgumentException();
                host=target.getHost();
                port=target.getPort();
                break;
            }
        }
        if (host.startsWith("[") && host.endsWith("]")) host=host.substring(1,host.length()-1);
        if (!host.matches("[a-zA-Z0-9._-]+|[a-fA-F0-9:]+") || port<1 || port>65535
                || db.contains("?") || db.contains("=") || db.contains("://")) throw new IllegalArgumentException();
        String dsn="host="+quote(host)+" port="+port+" dbname="+quote(db)+" user="+quote(user)+" password="+quote(pwd);
        String endpoint=host.contains(":") ? "["+host+"]" : host;
        // SQLAlchemy decodes userinfo, but treats the database path literally.
        String url="postgresql+psycopg://"+encode(user)+":"+encode(pwd)+"@"+endpoint+":"+port+"/"+db;
        // Default reads to read-only transactions even for a writer's account.
        // This is a guard against mistakes, not a substitute for PostgreSQL grants.
        if (!ref.write()) {
            String option="-c default_transaction_read_only=on";
            dsn+=" options="+quote(option);
            url+="?options="+encode(option);
        }
        var item=new LinkedHashMap<String,Object>();
        item.put("id",ref.id());
        item.put("name",row.get("name"));
        item.put("write",ref.write());
        item.put("ds_type","POSTGRESQL");
        item.put("host",host);
        item.put("port",port);
        item.put("database_name",db);
        item.put("username",user);
        item.put("password",pwd);
        item.put("gdal_dsn","PG:"+dsn);
        item.put("psycopg_dsn",dsn);
        item.put("sqlalchemy_url",url);
        return item;
    }
}
