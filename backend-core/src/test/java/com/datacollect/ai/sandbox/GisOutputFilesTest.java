package com.datacollect.ai.sandbox;

import com.datacollect.common.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.ZipFile;
import static org.junit.jupiter.api.Assertions.*;

class GisOutputFilesTest {
    @TempDir Path root;
    private final UUID job=UUID.randomUUID();
    private final ObjectMapper json=new ObjectMapper();

    private GisEvent.Output create(String relative,byte[] content) throws Exception {
        Path path=root.resolve(relative);
        Files.createDirectories(path.getParent());
        Files.write(path,content);
        return new GisEvent.Output(relative,content.length,HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(content)));
    }

    @Test void rejectsEscapesTamperingLinksAndInvalidContent() throws Exception {
        var report=create("report.json","{\"validationPassed\":true}".getBytes());
        for (String invalid:List.of("/x","../x","a/../b","a\\c","execution.json","sub/Execution.json","a//b","a.html")) {
            var file=new GisEvent.Output(invalid,1,"a".repeat(64));
            assertThrows(BusinessException.class,()->GisOutputFiles.select(job,List.of(report,file),List.of(invalid)));
        }
        var oversized=new GisEvent.Output("large.tif",SandboxStagingService.BYTES,"a".repeat(64));
        assertThrows(BusinessException.class,()->GisOutputFiles.select(job,List.of(report,oversized),List.of("large.tif")));
        assertThrows(BusinessException.class,()->GisOutputFiles.select(job,List.of(report),List.of("other.txt")));
        var bad=create("x.pdf","not a pdf".getBytes());
        var bundle=GisOutputFiles.select(job,List.of(report,bad),List.of("x.pdf")).get(1);
        Path frozen=root.resolve("copy");
        assertThrows(BusinessException.class,()->GisOutputFiles.freeze(root,bundle,frozen,json));
        var text=create("a/x.txt","original".getBytes());
        var valid=GisOutputFiles.select(job,List.of(report,text),List.of(text.path())).get(1);
        Path path=root.resolve(text.path());
        Files.writeString(path,"modified");
        assertThrows(BusinessException.class,()->GisOutputFiles.freeze(root,valid,frozen,json));
        Files.writeString(path,"original");
        Files.move(root.resolve("a"),root.resolve("b"));
        Files.createSymbolicLink(root.resolve("a"),root.resolve("b"));
        assertThrows(BusinessException.class,()->GisOutputFiles.freeze(root,valid,frozen,json));
    }

    @Test void bundlesShapefileAsOneDeterministicArchive() throws Exception {
        var report=create("report.json","{\"validationPassed\":true}".getBytes());
        byte[] header=new byte[100];
        header[2]=39;
        header[3]=10;
        var shp=create("dir/a.shp",header);
        var shx=create("dir/a.shx",header);
        var dbf=create("dir/a.dbf",new byte[33]);
        assertThrows(BusinessException.class,()->GisOutputFiles.select(job,List.of(report,shp),List.of(shp.path())));
        var bundles=GisOutputFiles.select(job,List.of(report,shp,shx,dbf),List.of(shp.path(),shx.path()));
        assertEquals(2,bundles.size());
        var archive=bundles.get(1);
        assertEquals("a.shp.zip",archive.name());
        Path target=root.resolve("test.zip");
        assertEquals(GisOutputFiles.freeze(root,archive,target,json),GisOutputFiles.freeze(root,archive,target,json));
        try (var zip=new ZipFile(target.toFile())) {
            assertEquals(List.of("dir/a.dbf","dir/a.shp","dir/a.shx"),zip.stream().map(e->e.getName()).toList());
        }
    }
}
