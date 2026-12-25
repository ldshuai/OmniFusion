package com.datacollect.ai.sandbox;

import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.zip.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Freeze the exact bytes read from the shared mount before sending them to object storage. */
final class GisOutputFiles {
    private static final Set<String> SHAPE = Set.of("shp","shx","dbf","prj","cpg","qix","sbn","sbx");
    private static final Map<String,String> TYPES = Map.ofEntries(
            Map.entry("gpkg","application/geopackage+sqlite3"), Map.entry("json","application/json"),
            Map.entry("geojson","application/geo+json"), Map.entry("png","image/png"),
            Map.entry("pdf","application/pdf"), Map.entry("tiff","image/tiff"), Map.entry("tif","image/tiff"),
            Map.entry("csv","text/csv"), Map.entry("txt","text/plain"), Map.entry("kml","application/vnd.google-earth.kml+xml"),
            Map.entry("jpg","image/jpeg"),Map.entry("jpeg","image/jpeg"));
    record Bundle(String path, String name, String mime, List<GisEvent.Output> entries) {}

    private static String suffix(String path) {
        return path.substring(path.lastIndexOf('.')+1).toLowerCase(Locale.ROOT);
    }

    static List<Bundle> select(UUID job, List<GisEvent.Output> outputs, List<String> selected) {
        new GisEvent(UUID.randomUUID(),job,1,"succeeded",null,null,null,outputs).validate(job);
        Map<String,String> membership=new HashMap<>();
        Map<String,List<GisEvent.Output>> groups=new TreeMap<>();
        for (var output:outputs) {
            String path=output.path();
            String lower=path.toLowerCase(Locale.ROOT);
            if (path.contains(":") || lower.endsWith("/execution.json") || lower.equals("execution.json"))
                throw invalid();
            int gdb=lower.indexOf(".gdb/");
            String key=path;
            if (gdb>=0) key=path.substring(0,gdb+4);
            else if (SHAPE.contains(suffix(path)) && path.contains("."))
                key=path.substring(0,path.lastIndexOf('.'))+".shp";
            membership.put(path,key);
            groups.computeIfAbsent(key,k->new ArrayList<>()).add(output);
        }
        var keys=new LinkedHashSet<String>();
        keys.add("report.json");
        for (String path:selected) {
            if (!membership.containsKey(path)) throw invalid();
            keys.add(membership.get(path));
        }
        var bundles=new ArrayList<Bundle>();
        for (String key:keys) {
            var entries=groups.get(key);
            entries.sort(Comparator.comparing(GisEvent.Output::path));
            String ext=suffix(key);
            boolean zip=ext.equals("shp") || ext.equals("gdb");
            if (ext.equals("shp") && !entries.stream().map(e->suffix(e.path())).toList().containsAll(List.of("shp","dbf","shx")))
                throw invalid();
            if (ext.equals("gdb") && entries.stream().noneMatch(e->suffix(e.path()).equals("gdbtable"))) throw invalid();
            if (!zip && !TYPES.containsKey(ext)) throw invalid();
            bundles.add(new Bundle(key,Path.of(key).getFileName()+(zip?".zip":""),
                    zip?"application/zip":TYPES.get(ext),entries));
        }
        return bundles;
    }

    static Path directory(Path home, String user, String thread, UUID job) throws IOException {
        Path root=home.toRealPath();
        for (String segment:List.of("users",user,"threads",SandboxStagingService.threadDirectory(thread),
                "user-data","outputs",job.toString())) {
            root=root.resolve(segment);
            if (!Files.isDirectory(root,NOFOLLOW_LINKS)) throw invalid();
        }
        return root;
    }

    static String freeze(Path root, Bundle bundle, Path target, ObjectMapper json) throws Exception {
        MessageDigest digest=MessageDigest.getInstance("SHA-256");
        try (var out=new DigestOutputStream(new BufferedOutputStream(Files.newOutputStream(target)),digest)) {
            if (bundle.mime().equals("application/zip")) {
                try (var zip=new ZipOutputStream(out)) {
                    for (var entry:bundle.entries()) {
                        var member=new ZipEntry(entry.path());
                        member.setTime(0);
                        zip.putNextEntry(member);
                        copy(root,entry,zip);
                        zip.closeEntry();
                    }
                }
            } else copy(root,bundle.entries().get(0),out);
        }
        if (bundle.path().equals("report.json") && (Files.size(target)>16*1024*1024 ||
                !json.readTree(target.toFile()).path("validationPassed").equals(com.fasterxml.jackson.databind.node.BooleanNode.TRUE)))
            throw invalid();
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void copy(Path root, GisEvent.Output entry, OutputStream out) throws Exception {
        Path file=root;
        for (String part:entry.path().split("/")) {
            file=file.resolve(part);
            if (Files.isSymbolicLink(file)) throw invalid();
        }
        if (!file.normalize().startsWith(root) || !Files.isRegularFile(file,NOFOLLOW_LINKS)
                || !file.toRealPath().startsWith(root) || Files.size(file)!=entry.size()
                || !Integer.valueOf(1).equals(Files.getAttribute(file,"unix:nlink",NOFOLLOW_LINKS))) throw invalid();
        var digest=MessageDigest.getInstance("SHA-256");
        try (var in=new DigestInputStream(Files.newInputStream(file,NOFOLLOW_LINKS),digest)) {
            byte[] head=in.readNBytes(512);
            String signature=HexFormat.of().formatHex(head);
            String text=new String(head,java.nio.charset.StandardCharsets.UTF_8).stripLeading();
            boolean valid=switch(suffix(entry.path())) {
                case "png" -> signature.startsWith("89504e470d0a1a0a");
                case "pdf" -> text.startsWith("%PDF-");
                case "jpg","jpeg" -> signature.startsWith("ffd8ff");
                case "gpkg" -> text.startsWith("SQLite format 3\0") && head.length>=72 &&
                        signature.substring(136,144).equals("47504b47");
                case "tif","tiff" -> signature.matches("^(4949(2a|2b)00|4d4d00(2a|2b)).*");
                case "json","geojson" -> text.startsWith("{") || text.startsWith("[");
                case "kml" -> text.startsWith("<kml") || text.startsWith("<?xml");
                case "shp","shx" -> signature.startsWith("0000270a") && head.length>=100;
                case "dbf" -> head.length>=32;
                case "csv","txt" -> !text.contains("\0");
                default -> true;
            };
            if (!valid) throw invalid();
            out.write(head);
            long remaining=entry.size()-head.length;
            byte[] buffer=new byte[128*1024];
            for (int n;(n=in.read(buffer))!=-1;) {
                remaining-=n;
                if (remaining<0) throw invalid();
                out.write(buffer,0,n);
            }
            if (remaining!=0 || !HexFormat.of().formatHex(digest.digest()).equals(entry.sha256())) throw invalid();
        }
    }

    static BusinessException invalid() { return new BusinessException(422,"GIS 成果路径、类型、大小或校验值无效"); }
}
