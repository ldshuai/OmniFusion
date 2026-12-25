package com.datacollect.ai.sandbox;

import com.datacollect.common.BusinessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.stream.LongStream;
import static org.junit.jupiter.api.Assertions.*;
import static com.datacollect.ai.sandbox.SandboxStagingService.*;

class GisRulesTest {
    @Test void cutoffIsExclusive() {
        Instant end=Instant.EPOCH.plusSeconds(20);
        assertEquals("inline",GisJobs.route("waiting",end.minusMillis(100),end,true));
        assertEquals("pending_resume",GisJobs.route("waiting",end,end,true));
        assertEquals("pending_resume",GisJobs.route("waiting",end.plusMillis(100),end,true));
        assertEquals("pending_resume",GisJobs.route("waiting",end.minusSeconds(15),end,false));
        assertEquals("pending_resume",GisJobs.route("pending_resume",end.minusSeconds(15),end,true));
    }

    @Test void limitsAndCompanions() {
        var items=LongStream.range(0,2001).mapToObj(i->new Input(i,"g","a"+i,"b","k",i==0?BYTES:0)).toList();
        validate(items.subList(0,2000));
        assertThrows(BusinessException.class,()->validate(items));
        var shp=new Input(3,"g","a.shp","b","k",1);
        assertThrows(BusinessException.class,()->validate(List.of(shp)));
        assertThrows(BusinessException.class,()->validate(List.of(items.get(0),items.get(1),new Input(2,"g","x","b","k",1))));
        validate(List.of(shp,new Input(4,"g","a.SHX","b","k",1),new Input(5,"g","a.dbf","b","k",1)));
    }

    @Test void rejectsLinksAndBadCallbacks(@TempDir Path base) throws Exception {
        Files.createSymbolicLink(base.resolve("workspace"),base);
        assertThrows(BusinessException.class,()->directory(base,"workspace","sub"));
        var controller=new GisCallbackController(null,null,"expected");
        assertThrows(BusinessException.class,()->controller.event(UUID.randomUUID(),"Bearer wrong",null));
        UUID job=UUID.randomUUID();
        var event=new GisEvent(UUID.randomUUID(),job,1,"failed",null,null,"postgres://sensitive",null);
        assertTrue(event.safe().isEmpty());
        assertThrows(BusinessException.class,()->event.validate(UUID.randomUUID()));
    }

    @Test void probeCarriesOnlyTypedEvidenceAndNeverGuessesCrs() throws Exception {
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
        var report=mapper.readTree("""
                {"crsKnown":false,"sourceEpsg":4326,"featureCount":7,"width":-2,"height":"999",
                 "message":"sensitive","download_url":"sensitive","password":"sensitive"}
                """);
        assertEquals(Map.of("crsKnown",false,"featureCount",7L),GisArtifacts.safeProbe(report));
        assertEquals(Map.of("crsKnown",true,"sourceEpsg",3857L),
                GisArtifacts.safeProbe(mapper.readTree("{\"crsKnown\":true,\"sourceEpsg\":3857}")));
    }

    @Test void outputQuotaIncludesReport() {
        UUID job=UUID.randomUUID();
        var report=new GisEvent.Output("report.json",32,"a".repeat(64));
        for (long extra:List.of(0L,1L)) {
            var outputs=List.of(report,new GisEvent.Output("demo.gpkg",BYTES-32+extra,"b".repeat(64)));
            if (extra==0) assertEquals(2,GisOutputFiles.select(job,outputs,List.of("demo.gpkg")).size());
            else assertThrows(BusinessException.class,()->GisOutputFiles.select(job,outputs,List.of("demo.gpkg")));
        }
    }
}
