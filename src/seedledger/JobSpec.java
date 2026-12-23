package seedledger;

import java.util.*;

/** A hardened Indexed Job for one batch, as JSON that kubectl accepts. */
final class JobSpec {
  private JobSpec() {}

  /** Where the Job finds its image, database and time limits. */
  record Options(
      String image,
      String pullPolicy,
      String host,
      String port,
      String database,
      String secret,
      int shards,
      int deadline,
      List<String> workArguments) {}

  static String render(Manifest m, Options o) {
    m.partition(0, o.shards());
    if (!m.image().isEmpty() && !m.image().equals(o.image()))
      throw new IllegalArgumentException("The manifest is bound to image " + m.image());
    var arguments = new ArrayList<>(List.of("work", m.id(), "--shards", "" + o.shards()));
    arguments.addAll(o.workArguments());
    var env =
        List.of(
            Map.of("name", "PGHOST", "value", o.host()),
            Map.of("name", "PGPORT", "value", o.port()),
            Map.of("name", "PGDATABASE", "value", o.database()),
            Map.of("name", "PGUSER", "value", Ledger.ROLE),
            Map.of("name", "SEEDLEDGER_PASSWORD_FILE", "value", "/run/ledger/pass"),
            Map.of("name", "SEEDLEDGER_IMAGE", "value", o.image()),
            Map.of(
                "name",
                "POD_UID",
                "valueFrom",
                Map.of("fieldRef", Map.of("fieldPath", "metadata.uid"))));
    var container =
        Map.of(
            "name", "worker",
            "image", o.image(),
            "imagePullPolicy", o.pullPolicy(),
            "args", arguments,
            "env", env,
            "volumeMounts",
                List.of(
                    Map.of("name", "pass", "mountPath", "/run/ledger", "readOnly", true),
                    Map.of("name", "tmp", "mountPath", "/tmp")),
            "securityContext",
                Map.of(
                    "allowPrivilegeEscalation", false,
                    "readOnlyRootFilesystem", true,
                    "capabilities", Map.of("drop", List.of("ALL"))),
            "resources",
                Map.of(
                    "requests", Map.of("cpu", "100m", "memory", "96Mi"),
                    "limits", Map.of("cpu", "1", "memory", "320Mi")));
    var pod =
        Map.of(
            "automountServiceAccountToken", false,
            "restartPolicy", "Never",
            "securityContext",
                Map.of(
                    "runAsNonRoot", true,
                    "runAsUser", 10001,
                    "runAsGroup", 10001,
                    "fsGroup", 10001,
                    "seccompProfile", Map.of("type", "RuntimeDefault")),
            "volumes",
                List.of(
                    Map.of(
                        "name",
                        "pass",
                        "secret",
                        Map.of(
                            "secretName",
                            o.secret(),
                            "defaultMode",
                            0440,
                            "items",
                            List.of(Map.of("key", "pass", "path", "pass")))),
                    Map.of("name", "tmp", "emptyDir", Map.of("sizeLimit", "128Mi"))),
            "containers", List.of(container));
    // Retrying cannot repair a nondeterministic workload, so a conflict ends the Job at once.
    var policy =
        Map.of(
            "rules",
            List.of(
                Map.of(
                    "action",
                    "FailJob",
                    "onExitCodes",
                    Map.of(
                        "containerName", "worker",
                        "operator", "In",
                        "values", List.of(Main.CONFLICT)))));
    return Json.write(
        Map.of(
            "apiVersion",
            "batch/v1",
            "kind",
            "Job",
            "metadata",
            Map.of("name", m.id()),
            "spec",
            Map.of(
                "completionMode", "Indexed",
                "completions", o.shards(),
                "parallelism", Math.min(o.shards(), 8),
                "backoffLimit", 4,
                "activeDeadlineSeconds", o.deadline(),
                "podFailurePolicy", policy,
                "template", Map.of("spec", pod))));
  }
}
