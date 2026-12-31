package ch.chillcode.sonar.quality.mutation.api;

import static ch.chillcode.sonar.quality.mutation.api.LocalConnectors.answer;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.chillcode.sonar.quality.mutation.parser.MutationReportParser;
import ch.chillcode.sonar.quality.mutation.storage.MutationReportStorageService;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.sonar.api.config.Configuration;
import org.sonar.api.server.ws.LocalConnector;
import org.sonar.api.server.ws.Request;
import org.sonar.api.server.ws.WebService;

/** {@code state_delete}: system administrators only (#100 item 2). */
class MutationStateDeleteTest {

  @TempDir Path root;
  private MutationReportStorageService storage;

  @BeforeEach
  void setUp() throws Exception {
    Configuration config = mock(Configuration.class);
    when(config.get("chillcode.mutation.storage")).thenReturn(Optional.of(root.toString()));
    storage = new MutationReportStorageService(config);
    storage.storeState("proj", "main", "pit-history.bin", new ByteArrayInputStream(new byte[] {1}));
  }

  private Path state(String branch, String name) {
    return root.resolve("@mutation-state/proj").resolve(branch).resolve(name);
  }

  /** api/users/current with the given global permissions; batch/project allows {@code proj}. */
  private static LocalConnector caller(String globalPermissions) {
    return call -> {
      if ("api/users/current".equals(call.getPath())) {
        return answer(
            200, "{\"isLoggedIn\":true,\"permissions\":{\"global\":[" + globalPermissions + "]}}");
      }
      if ("batch/project".equals(call.getPath())) {
        return answer("proj".equals(call.getParam("key")) ? 200 : 403, "{}");
      }
      return answer(404, "{}");
    };
  }

  private static final LocalConnector ADMIN = caller("\"admin\",\"scan\"");

  private static Request request(LocalConnector connector, String branch, String name) {
    Request request = mock(Request.class);
    when(request.localConnector()).thenReturn(connector);
    when(request.mandatoryParam("projectKey")).thenReturn("proj");
    when(request.param("branch")).thenReturn(branch);
    when(request.mandatoryParam("name")).thenReturn(name);
    when(request.param("name")).thenReturn(name);
    return request;
  }

  private static RecordingResponse call(MutationReportStorageService storage, Request request)
      throws Exception {
    MutationWebService service = new MutationWebService(new MutationReportParser(), storage);
    WebService.Context context = new WebService.Context();
    service.define(context);
    RecordingResponse response = new RecordingResponse();
    context
        .controller("api/chillcode_mutation")
        .action("state_delete")
        .handler()
        .handle(request, response);
    return response;
  }

  @Test
  void anAdminDeletesTheStateAndItsEmptiedDirectories() throws Exception {
    RecordingResponse response = call(storage, request(ADMIN, "main", "pit-history.bin"));

    assertNull(response.status(), response.body()); // JSON answer, servlet default 200
    assertTrue(response.body().contains("\"status\":\"deleted\""), response.body());
    assertTrue(response.body().contains("\"name\":\"pit-history.bin\""), response.body());
    assertFalse(Files.exists(state("main", "pit-history.bin")));
    assertFalse(Files.exists(root.resolve("@mutation-state/proj")), "emptied dirs removed");
    assertTrue(Files.isDirectory(root.resolve("@mutation-state")));
  }

  @Test
  void otherStateOfTheBranchAndProjectStays() throws Exception {
    storage.storeState("proj", "main", "other.bin", new ByteArrayInputStream(new byte[] {2}));
    storage.storeState("proj", "develop", "x.bin", new ByteArrayInputStream(new byte[] {3}));

    call(storage, request(ADMIN, "main", "pit-history.bin"));

    assertTrue(Files.exists(state("main", "other.bin")));
    assertTrue(Files.exists(state("develop", "x.bin")));

    call(storage, request(ADMIN, "main", "other.bin"));
    assertFalse(Files.exists(state("main", "x").getParent()), "emptied branch dir removed");
    assertTrue(Files.exists(state("develop", "x.bin")), "the project dir still holds develop");
  }

  @Test
  void answersNotFoundForAMissingState() throws Exception {
    RecordingResponse response = call(storage, request(ADMIN, "main", "absent.bin"));

    assertEquals(404, response.status());
    assertEquals("Not Found", response.body());
    assertTrue(Files.exists(state("main", "pit-history.bin")));
  }

  @Test
  void neverDeletesALinkOrItsTarget(@TempDir Path outside) throws Exception {
    Path target = Files.write(outside.resolve("t"), new byte[] {9});
    Path link = Files.createSymbolicLink(state("main", "link.bin"), target);

    assertEquals(404, call(storage, request(ADMIN, "main", "link.bin")).status());

    assertTrue(Files.isSymbolicLink(link));
    assertTrue(Files.exists(target));
  }

  @Test
  void answersUnauthorizedToAnAnonymousCallerBeforeTouchingStorage() throws Exception {
    MutationReportStorageService mocked = mock(MutationReportStorageService.class);
    Request request =
        request(call -> answer(200, "{\"isLoggedIn\":false}"), "main", "pit-history.bin");

    RecordingResponse response = call(mocked, request);

    assertEquals(401, response.status());
    verifyNoInteractions(mocked);
    verify(request, never()).mandatoryParam(anyString());
  }

  /** Execute Analysis on the project (and global scan) is not enough to delete state. */
  @ParameterizedTest
  @ValueSource(strings = {"\"scan\"", "\"scan\",\"provisioning\",\"gateadmin\"", ""})
  void answersForbiddenToANonAdminEvenWithExecuteAnalysis(String permissions) throws Exception {
    RecordingResponse response =
        call(storage, request(caller(permissions), "main", "pit-history.bin"));

    assertEquals(403, response.status());
    assertTrue(Files.exists(state("main", "pit-history.bin")));
  }

  @Test
  void failsClosedWhenTheProbeFails() throws Exception {
    LocalConnector failing =
        call -> {
          throw new IllegalStateException("probe failed");
        };

    assertEquals(403, call(storage, request(failing, "main", "pit-history.bin")).status());
    assertTrue(Files.exists(state("main", "pit-history.bin")));
  }

  @ParameterizedTest
  @ValueSource(strings = {"../x", ".hidden", "a/b", ""})
  void answersBadRequestForAnInvalidName(String name) throws Exception {
    RecordingResponse response = call(storage, request(ADMIN, "main", name));

    assertEquals(400, response.status());
    assertTrue(Files.exists(state("main", "pit-history.bin")));
  }

  @ParameterizedTest
  @ValueSource(strings = {".", ".."})
  void answersBadRequestForADotOnlyBranch(String branch) throws Exception {
    assertEquals(400, call(storage, request(ADMIN, branch, "pit-history.bin")).status());
    assertTrue(Files.exists(state("main", "pit-history.bin")));
  }

  private RecordingResponse inventory(LocalConnector connector) throws Exception {
    Request request = mock(Request.class);
    when(request.localConnector()).thenReturn(connector);
    WebService.Context context = new WebService.Context();
    new MutationWebService(new MutationReportParser(), storage).define(context);
    RecordingResponse response = new RecordingResponse();
    context
        .controller("api/chillcode_mutation")
        .action("legacy_inventory")
        .handler()
        .handle(request, response);
    return response;
  }

  @Test
  void anAdminReadsTheLegacyInventory() throws Exception {
    Files.createDirectories(root.resolve("a_b/main"));
    Files.writeString(root.resolve("a_b/main/current.json.gz"), "x");
    Files.createDirectories(root.resolve("c_d/main"));

    RecordingResponse response = inventory(ADMIN);

    assertTrue(response.body().contains("\"project\":\"a_b\""), response.body());
    assertTrue(response.body().contains("\"status\":\"NO_OWNER\""), response.body());
    assertTrue(response.body().contains("\"newestReportAt\":\"2"), response.body());
  }

  @Test
  void theLegacyInventoryIsRefusedWithoutAdminPermission() throws Exception {
    Files.createDirectories(root.resolve("a_b/main"));

    RecordingResponse scanner = inventory(caller("\"scan\""));
    RecordingResponse anonymous = inventory(LocalConnectors.anonymous());

    assertEquals(403, scanner.status());
    assertEquals(401, anonymous.status());
    assertFalse(scanner.body().contains("a_b"), scanner.body());
    assertFalse(anonymous.body().contains("a_b"), anonymous.body());
  }
}
