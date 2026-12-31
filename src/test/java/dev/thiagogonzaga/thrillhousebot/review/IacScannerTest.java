/*
 * Copyright 2026 Thiago Gonzaga
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.thiagogonzaga.thrillhousebot.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** #60: the risky infrastructure-as-code half of the deterministic security scan. */
class IacScannerTest {

  /** A new file's patch: every line added, starting at line 1. */
  private static PatchLines added(String... lines) {
    var sb = new StringBuilder("@@ -0,0 +1," + lines.length + " @@\n");
    for (var line : lines) {
      sb.append('+').append(line).append('\n');
    }
    return PatchLines.parse(sb.toString());
  }

  /** A raw patch, one line per argument. */
  private static PatchLines patch(String... lines) {
    return PatchLines.parse(String.join("\n", lines) + "\n");
  }

  private static List<IacScanner.Hit> scanNew(String filename, String... lines) {
    return IacScanner.scan(filename, added(lines), true);
  }

  private static List<SecurityRule> rules(List<IacScanner.Hit> hits) {
    return hits.stream().map(IacScanner.Hit::rule).toList();
  }

  // --- admin port open to the internet ---

  @Test
  void terraformIngressOpeningSshToTheWorldIsReportedAndItsEgressIsNot() {
    var hits =
        scanNew(
            "infra/sg.tf",
            "resource \"aws_security_group\" \"bastion\" {",
            "  ingress {",
            "    from_port   = 22",
            "    to_port     = 22",
            "    protocol    = \"tcp\"",
            "    cidr_blocks = [\"0.0.0.0/0\"]",
            "  }",
            "  egress {",
            "    from_port   = 0",
            "    to_port     = 0",
            "    protocol    = \"-1\"",
            "    cidr_blocks = [\"0.0.0.0/0\"]",
            "  }",
            "}");
    assertEquals(List.of(SecurityRule.OPEN_ADMIN_PORT), rules(hits));
    assertEquals(6, hits.get(0).line());
    assertEquals("    cidr_blocks = [\"0.0.0.0/0\"]", hits.get(0).text());
  }

  @Test
  void anIngressOnAWebPortIsNotReported() {
    assertTrue(
        scanNew(
                "sg.tf",
                "ingress {",
                "  from_port = 443",
                "  to_port = 443",
                "  protocol = \"tcp\"",
                "  cidr_blocks = [\"0.0.0.0/0\"]",
                "}")
            .isEmpty());
  }

  @Test
  void anIngressOnEveryPortOrProtocolIsReported() {
    assertEquals(
        1,
        scanNew(
                "sg.tf",
                "ingress {",
                "  from_port = 0",
                "  to_port = 65535",
                "  protocol = \"tcp\"",
                "  cidr_blocks = [",
                "    \"0.0.0.0/0\",",
                "  ]",
                "}")
            .size());
    assertEquals(
        1,
        scanNew(
                "sg.tf",
                "ingress {",
                "  from_port = 0",
                "  to_port = 0",
                "  protocol = \"-1\"",
                "  ipv6_cidr_blocks = [\"::/0\"]",
                "}")
            .size());
  }

  @Test
  void aSecurityGroupRuleNamingItsDirectionAfterTheCidrIsReported() {
    var hits =
        scanNew(
            "rules.tf",
            "resource \"aws_security_group_rule\" \"rdp\" {",
            "  cidr_blocks       = [\"0.0.0.0/0\"]",
            "  from_port         = 3389",
            "  to_port           = 3389",
            "  protocol          = \"tcp\"",
            "  type              = \"ingress\"",
            "}");
    assertEquals(List.of(SecurityRule.OPEN_ADMIN_PORT), rules(hits));
  }

  @Test
  void anOpenCidrWithNoDirectionOrNoPortsInTheHunkIsNotReported() {
    assertTrue(
        scanNew(
                "vpc.tf",
                "resource \"aws_route\" \"r\" {",
                "  destination_cidr_block = \"0.0.0.0/0\"",
                "}")
            .isEmpty());
    assertTrue(scanNew("sg.tf", "ingress {", "  cidr_blocks = [\"0.0.0.0/0\"]", "}").isEmpty());
  }

  @Test
  void aCommentedOutRuleIsNotReported() {
    assertTrue(
        scanNew(
                "sg.tf",
                "ingress {",
                "  from_port = 22",
                "  to_port = 22",
                "  # cidr_blocks = [\"0.0.0.0/0\"]",
                "}")
            .isEmpty());
  }

  @Test
  void cloudFormationYamlReportsOnlyTheAdminPortItem() {
    var hits =
        scanNew(
            "template.yaml",
            "      SecurityGroupIngress:",
            "        - IpProtocol: tcp",
            "          FromPort: 22",
            "          ToPort: 22",
            "          CidrIp: 0.0.0.0/0",
            "        - IpProtocol: tcp",
            "          FromPort: 443",
            "          ToPort: 443",
            "          CidrIp: 0.0.0.0/0");
    assertEquals(1, hits.size());
    assertEquals(5, hits.get(0).line());
  }

  @Test
  void cloudFormationJsonOnOneLine() {
    var hits =
        scanNew(
            "stack.json",
            "\"SecurityGroupIngress\": [",
            "  { \"IpProtocol\": \"tcp\", \"FromPort\": 5985, \"ToPort\": 5986, \"CidrIp\": \"0.0.0.0/0\" },",
            "  { \"IpProtocol\": \"tcp\", \"FromPort\": 80, \"ToPort\": 80, \"CidrIp\": \"0.0.0.0/0\" }",
            "]");
    assertEquals(1, hits.size());
    assertEquals(2, hits.get(0).line());
  }

  @Test
  void gcpFirewallPortListsAndRanges() {
    assertEquals(
        1,
        scanNew(
                "fw.tf",
                "resource \"google_compute_firewall\" \"ssh\" {",
                "  allow {",
                "    protocol = \"tcp\"",
                "    ports    = [\"20-25\"]",
                "  }",
                "  source_ranges = [\"0.0.0.0/0\"]",
                "}")
            .size());
    assertTrue(
        scanNew(
                "fw.tf",
                "resource \"google_compute_firewall\" \"web\" {",
                "  source_ranges = [\"0.0.0.0/0\"]",
                "  ports = [\"80\", \"443\"]",
                "}")
            .isEmpty());
  }

  @Test
  void anOverlongPortNumberNeitherFailsTheScanNorReadsAsAnAdminPort() {
    assertTrue(
        scanNew(
                "fw.tf",
                "ingress {",
                "  from_port = 123456789012",
                "  to_port = 123456789012",
                "  cidr_blocks = [\"0.0.0.0/0\"]",
                "}")
            .isEmpty());
    assertTrue(
        scanNew("fw.tf", "  source_ranges = [\"0.0.0.0/0\"]", "  ports = [\"99999999999\"]")
            .isEmpty());
  }

  @Test
  void aLonePortBoundOrMinusOneIsReadAsTheRange() {
    assertEquals(
        1,
        scanNew(
                "t.yaml",
                "SecurityGroupIngress:",
                "  - IpProtocol: tcp",
                "    FromPort: 22",
                "    CidrIp: 0.0.0.0/0")
            .size());
    assertEquals(
        1,
        scanNew(
                "t.yaml",
                "SecurityGroupIngress:",
                "  - IpProtocol: tcp",
                "    ToPort: 3389",
                "    CidrIp: 0.0.0.0/0")
            .size());
    assertEquals(
        1,
        scanNew(
                "t.yaml",
                "SecurityGroupIngress:",
                "  - IpProtocol: tcp",
                "    FromPort: -1",
                "    ToPort: -1",
                "    CidrIp: 0.0.0.0/0")
            .size());
  }

  @Test
  void theCidrOnTheFirstLineOfAListItemReadsTheItemBelowIt() {
    assertEquals(
        1,
        scanNew(
                "t.yaml",
                "SecurityGroupIngress:",
                "  - CidrIp: 0.0.0.0/0",
                "    FromPort: 22",
                "    ToPort: 22",
                "  - CidrIp: 10.0.0.0/8",
                "    FromPort: 443")
            .size());
  }

  @Test
  void aClosedBlockAboveEndsTheSearchForTheDirection() {
    var ingress =
        scanNew(
            "r.tf",
            "resource \"aws_security_group_rule\" \"out\" {",
            "  type = \"egress\"",
            "}",
            "resource \"aws_security_group_rule\" \"ssh\" {",
            "  cidr_blocks = [\"0.0.0.0/0\"]",
            "  from_port   = 22",
            "  to_port     = 22",
            "  type        = \"ingress\"",
            "}");
    assertEquals(1, ingress.size());
    assertEquals(5, ingress.get(0).line());
    assertTrue(
        scanNew(
                "r.tf",
                "resource \"aws_security_group_rule\" \"ssh\" {",
                "  cidr_blocks = [\"0.0.0.0/0\"]",
                "  from_port   = 22",
                "  to_port     = 22",
                "  type        = \"egress\"",
                "}")
            .isEmpty());
  }

  @Test
  void contextNeverCrossesAHunkOrTheWindow() {
    // The ingress block opens in the first hunk; the second hunk alone says nothing of direction.
    var split =
        patch(
            "@@ -1,3 +1,3 @@",
            " ingress {",
            "   from_port = 22",
            "   to_port = 22",
            "@@ -40,1 +40,2 @@",
            "+  cidr_blocks = [\"0.0.0.0/0\"]",
            " }");
    assertTrue(IacScanner.scan("sg.tf", split, false).isEmpty());

    var padding = new ArrayList<String>();
    padding.add("ingress {");
    padding.add("  from_port = 22");
    padding.add("  to_port = 22");
    for (int i = 0; i < 20; i++) {
      padding.add("  description_" + i + " = \"x\"");
    }
    padding.add("  cidr_blocks = [\"0.0.0.0/0\"]");
    for (int i = 0; i < 20; i++) {
      padding.add("  tag_" + i + " = \"y\"");
    }
    padding.add("}");
    assertTrue(scanNew("sg.tf", padding.toArray(String[]::new)).isEmpty());
  }

  @Test
  void aRuleAtTheEndOfAHunkReadsItsResourceFromThatHunkOnly() {
    var patch =
        patch(
            "@@ -1,3 +1,4 @@",
            "   allow {",
            "     ports = [\"22\"]",
            "   }",
            "+  source_ranges = [\"0.0.0.0/0\"]",
            "@@ -50,1 +51,1 @@",
            "-x",
            "+ports = [\"80\"]");
    assertEquals(1, IacScanner.scan("fw.tf", patch, false).size());
    assertEquals(
        1,
        scanNew(
                "t.yaml",
                "SecurityGroupIngress:",
                "  - IpProtocol: tcp",
                "    FromPort: 0",
                "    ToPort: -1",
                "    CidrIp: 0.0.0.0/0")
            .size());
  }

  @Test
  void aSiblingEgressProtocolIsNotReadAsAnIngressWithoutPorts() {
    assertTrue(
        scanNew(
                "web.tf",
                "resource \"aws_security_group\" \"web\" {",
                "  ingress {",
                "    cidr_blocks = [\"0.0.0.0/0\"]",
                "  }",
                "  egress {",
                "    from_port = 0",
                "    to_port   = 0",
                "    protocol  = \"-1\"",
                "  }",
                "}")
            .isEmpty());
  }

  @Test
  void aBlankLineInsideTheResourceDoesNotEndIt() {
    assertEquals(
        1,
        scanNew(
                "fw.tf",
                "resource \"google_compute_firewall\" \"rdp\" {",
                "  allow {",
                "    ports = [\"3389\"]",
                "  }",
                "",
                "  source_ranges = [\"::/0\"]",
                "",
                "}")
            .size());
  }

  @Test
  void slashCommentsAndContainerfilesAreRecognized() {
    assertTrue(
        scanNew(
                "sg.tf",
                "ingress {",
                "  from_port = 22",
                "  to_port = 22",
                "  // cidr_blocks = [\"0.0.0.0/0\"]",
                "}")
            .isEmpty());
    assertEquals(1, scanNew("Containerfile", "FROM x", "USER root").size());
  }

  // --- public S3 bucket ---

  @Test
  void publicBucketSettings() {
    assertEquals(
        List.of(SecurityRule.PUBLIC_BUCKET), rules(scanNew("s3.tf", "  acl = \"public-read\"")));
    assertEquals(
        List.of(SecurityRule.PUBLIC_BUCKET),
        rules(scanNew("s3.tf", "  block_public_acls = false")));
    assertEquals(
        List.of(SecurityRule.PUBLIC_BUCKET),
        rules(scanNew("stack.yaml", "      AccessControl: PublicReadWrite")));
    assertEquals(
        List.of(SecurityRule.PUBLIC_BUCKET),
        rules(scanNew("stack.json", "  \"RestrictPublicBuckets\": false,")));
    assertTrue(scanNew("s3.tf", "  acl = \"private\"").isEmpty());
    assertTrue(scanNew("s3.tf", "  block_public_acls = true").isEmpty());
  }

  // --- IAM wildcard ---

  @Test
  void anAllowStatementOnEveryActionAndResourceIsReported() {
    var hits =
        scanNew(
            "policy.json",
            "  \"Statement\": [{",
            "    \"Effect\": \"Allow\",",
            "    \"Action\": \"*\",",
            "    \"Resource\": \"*\"",
            "  }]");
    assertEquals(List.of(SecurityRule.IAM_WILDCARD), rules(hits));
    assertEquals(3, hits.get(0).line());
    assertEquals(
        List.of(SecurityRule.IAM_WILDCARD),
        rules(
            scanNew(
                "policy.json",
                "{\"Statement\": [{\"Effect\": \"Allow\", \"Action\": \"*\","
                    + " \"Resource\": \"*\"}]}")));
    assertEquals(
        1,
        scanNew(
                "p.json",
                "{",
                "  \"Action\": [\"*\", \"s3:GetObject\"],",
                "  \"Resource\": \"*\"",
                "}")
            .size());
    assertEquals(
        1,
        scanNew("iam.tf", "statement {", "  actions   = [\"*\"]", "  resources = [\"*\"]", "}")
            .size());
  }

  @Test
  void iamNearMisses() {
    assertTrue(
        scanNew(
                "p.json",
                "{",
                "  \"Effect\": \"Deny\",",
                "  \"Action\": \"*\",",
                "  \"Resource\": \"*\"",
                "}")
            .isEmpty());
    assertTrue(
        scanNew(
                "p.json",
                "{",
                "  \"Action\": \"*\",",
                "  \"Resource\": \"arn:aws:s3:::logs/*\"",
                "}")
            .isEmpty());
    assertTrue(
        scanNew("p.json", "{", "  \"NotAction\": \"*\",", "  \"Resource\": \"*\"", "}").isEmpty());
    assertTrue(
        scanNew("p.json", "{", "  \"Action\": \"s3:*\",", "  \"Resource\": \"*\"", "}").isEmpty());
  }

  @Test
  void aWildcardAnywhereInAOneLineActionListIsReported() {
    for (var actions :
        List.of(
            "[\"*\", \"s3:GetObject\"]",
            "[\"s3:GetObject\", \"*\", \"s3:PutObject\"]",
            "[\"s3:GetObject\", \"s3:*\", \"*\"]",
            "[ '*' ]")) {
      var hits =
          scanNew("p.json", "{", "  \"Action\": " + actions + ",", "  \"Resource\": \"*\"", "}");
      assertEquals(List.of(SecurityRule.IAM_WILDCARD), rules(hits), actions);
      assertEquals(2, hits.get(0).line(), actions);
    }
    assertEquals(
        1,
        scanNew(
                "iam.tf",
                "statement {",
                "  actions   = [\"s3:GetObject\", \"*\"]",
                "  resources = [\"arn:aws:s3:::logs/*\", \"*\"]",
                "}")
            .size());
  }

  @Test
  void aWildcardAfterArbitrarilyManyOrWideElementsIsReported() {
    for (int preceding : List.of(65, 500, 2000)) {
      var actions = "[" + "\"s3:GetObject\", ".repeat(preceding) + "\"*\"]";
      var resources = "[\"" + "a".repeat(5000) + "\", \"*\"]";
      assertEquals(
          List.of(SecurityRule.IAM_WILDCARD),
          rules(
              scanNew(
                  "p.json",
                  "{",
                  "  \"Action\": " + actions + ",",
                  "  \"Resource\": " + resources,
                  "}")));
    }
  }

  @Test
  void wildcardListsReadEscapesAndRejectUnprovenValues() {
    assertEquals(
        List.of(SecurityRule.IAM_WILDCARD),
        rules(
            scanNew(
                "p.json",
                "  \"Action\": [\"s3:Get\\\"Object\", \"*\"],",
                "  \"Resource\": \"*\"")));
    for (var actions :
        List.of(
            "\"x\"",
            "",
            "[]",
            "[",
            "[42]",
            "[foo]",
            "[), \"*\"]",
            "[var.action /",
            "var.action",
            "[, \"*\"]",
            "[format(\"s3:%s\", \"GetObject\"], \"*\"]",
            "[var.action // , \"*\"]",
            "[var.action /* , \"*\"]",
            "[/* unclosed]",
            "[var.action # , \"*\"]",
            "[\"*\" 42]",
            "[\"*\"",
            "[\"unterminated, \"*\"]",
            "\"*\"x")) {
      assertTrue(
          scanNew("p.json", "  \"Action\": " + actions, "  \"Resource\": \"*\"").isEmpty(),
          actions);
    }
  }

  @Test
  void aTerraformWildcardListKeepsItsTrailingComma() {
    assertEquals(
        List.of(SecurityRule.IAM_WILDCARD),
        rules(
            scanNew(
                "iam.tf",
                "statement {",
                "  actions = [\"s3:GetObject\", \"*\", ]",
                "  resources = [\"*\",]",
                "}")));
  }

  @Test
  void aTerraformTrailingCommaDoesNotInventAWildcard() {
    assertTrue(
        scanNew(
                "iam.tf",
                "statement {",
                "  actions = [\"s3:GetObject\", ]",
                "  resources = [\"*\",]",
                "}")
            .isEmpty());
  }

  @Test
  void aProvenWildcardSurvivesUnrelatedLaterListItems() {
    for (var actions :
        List.of("[\"*\", var.extra_action]", "[\"s3:GetObject\", \"*\", var.extra_action]")) {
      for (var resources : List.of("[\"*\"]", "[\"*\", var.bucket_arn]")) {
        assertEquals(
            List.of(SecurityRule.IAM_WILDCARD),
            rules(
                scanNew(
                    "iam.tf",
                    "statement {",
                    "  actions = " + actions,
                    "  resources = " + resources,
                    "}")),
            actions + " / " + resources);
      }
    }
    for (var actions :
        List.of("[\"*\", s3:GetObject]", "[\"s3:GetObject\", \"*\", s3:PutObject]")) {
      assertEquals(
          List.of(SecurityRule.IAM_WILDCARD),
          rules(scanNew("p.yaml", "Action: " + actions, "Resource: [\"*\", arn:aws:s3:::logs]")),
          actions);
    }
  }

  @Test
  void aWildcardAfterOpaqueListItemsIsReported() {
    for (var actions :
        List.of(
            "[var.extra_action, \"*\"]",
            "[var.extra_action /* ordinary, comment */, \"*\"]",
            "[format(\"s3:%s\", \"Get,Object\"), \"*\"]",
            "[local.actions[0], \"*\"]",
            "[(8/2 > 1 ? var.extra_action : \"s3:GetObject\"), \"*\"]",
            "[lookup({ action = \"s3:GetObject\" }, \"action\"), \"*\"]")) {
      assertEquals(
          List.of(SecurityRule.IAM_WILDCARD),
          rules(
              scanNew(
                  "iam.tf",
                  "statement {",
                  "  actions = " + actions,
                  "  resources = [var.bucket_arn, \"*\"]",
                  "}")),
          actions);
    }
    assertEquals(
        List.of(SecurityRule.IAM_WILDCARD),
        rules(
            scanNew(
                "p.yaml",
                "Action: [s3:GetObject, \"*\", s3:PutObject]",
                "Resource: [arn:aws:s3:::logs, \"*\"]")));
  }

  @Test
  void blockCommentsAroundAWildcardAreListTrivia() {
    for (var actions :
        List.of(
            "[/* ordinary */ \"*\"]",
            "[\"*\" /* ordinary */]",
            "[var.action, /* ordinary */ \"*\" /* ordinary */, var.other]")) {
      assertEquals(
          List.of(SecurityRule.IAM_WILDCARD),
          rules(
              scanNew(
                  "iam.tf", "statement {", "  actions = " + actions, "  resources = [\"*\"]", "}")),
          actions);
    }
  }

  @Test
  void scalarWildcardsPermitTheFilesActualTrailingLineComment() {
    for (var comment : List.of("# everything", "// everything")) {
      assertEquals(
          List.of(SecurityRule.IAM_WILDCARD),
          rules(
              scanNew(
                  "iam.tf",
                  "statement {",
                  "  actions = \"*\" " + comment,
                  "  resources = \"*\" " + comment,
                  "}")),
          comment);
    }
    assertEquals(
        List.of(SecurityRule.IAM_WILDCARD),
        rules(
            scanNew(
                "p.yaml",
                "Statement:",
                "  Action: \"*\" # everything",
                "  Resource: \"*\" # everything")));
    assertEquals(
        List.of(SecurityRule.IAM_WILDCARD),
        rules(
            scanNew(
                "iam.tf",
                "statement {",
                "  actions = \"*\"// everything",
                "  resources = \"*\"# everything",
                "}")));
  }

  @Test
  void trailingCommentRecognitionDoesNotInventAWildcard() {
    for (var action :
        List.of(
            "[var.action # , \"*\"]",
            "[var.action // , \"*\"]",
            "var.action # actions = \"*\"",
            "var.action // actions = \"*\"",
            "\"s3:GetObject\" # actions = \"*\"",
            "\"s3:GetObject\" // actions = \"*\"")) {
      assertTrue(
          scanNew("iam.tf", "statement {", "  actions = " + action, "  resources = [\"*\"]", "}")
              .isEmpty(),
          action);
    }
    for (var file : List.of("p.json", "p.yaml")) {
      assertTrue(
          scanNew(file, "{", "  Action: \"*\" // unsupported comment", "  Resource: \"*\"", "}")
              .isEmpty(),
          file);
    }
    assertTrue(
        scanNew("p.json", "{", "  Action: \"*\" # unsupported comment", "  Resource: \"*\"", "}")
            .isEmpty());
    assertTrue(
        scanNew("p.yaml", "Statement:", "  Action: \"*\"# not separated", "  Resource: \"*\"")
            .isEmpty());
  }

  @Test
  void aYamlScalarDoesNotAcquireTerraformBlockCommentSyntax() {
    assertTrue(
        scanNew(
                "p.yaml",
                "Statement:",
                "  Action: \"*\" /* not YAML */# comment",
                "  Resource: \"*\"")
            .isEmpty());
  }

  @Test
  void anOpaqueSettingDoesNotHideALaterWildcardSettingOnTheSameLine() {
    assertEquals(
        List.of(SecurityRule.IAM_WILDCARD),
        rules(
            scanNew(
                "p.yaml",
                "Statement: [{Action: !Ref ReadActions, Resource: !Ref ReadResources}, {Action: \"*\", Resource: \"*\"}]")));
    assertEquals(
        List.of(SecurityRule.IAM_WILDCARD),
        rules(
            scanNew(
                "iam.tf",
                "policies = [{actions = var.read_actions, resources = var.read_resources}, {actions = [\"*\"], resources = [\"*\"]}]")));
    assertTrue(
        scanNew(
                "iam.tf",
                "policies = [{actions = \"s3:\" == var.prefix ? local.by_name[\"Action: '*'\"] : [\"s3:GetObject\"], resources = [\"*\"]}]")
            .isEmpty());
  }

  @Test
  void yamlPlainScalarPunctuationDoesNotHideALaterWildcard() {
    for (var value :
        List.of(
            "arn:aws:s3:::bucket/*",
            "https://example.com/docs",
            "arn:aws:s3:::bucket#frag",
            "owner's-read",
            "read (primary",
            "read\"label",
            "!Ref \"read, actions\"",
            "'path\\'",
            "/* ordinary YAML text */")) {
      assertEquals(
          List.of(SecurityRule.IAM_WILDCARD),
          rules(
              scanNew(
                  "p.yaml",
                  "Statement:",
                  "  Action: [" + value + ", \"*\"]",
                  "  Resource: [" + value + ", \"*\"]")),
          value);
    }
  }

  @Test
  void yamlOpaqueScalarPunctuationDoesNotHideALaterSetting() {
    for (var value :
        List.of(
            "https://example.com/docs",
            "arn:aws:s3:::bucket#frag",
            "arn:aws:s3:::bucket/*",
            "owner's-read",
            "read (primary",
            "read\"label")) {
      assertEquals(
          List.of(SecurityRule.IAM_WILDCARD),
          rules(
              scanNew(
                  "p.yaml",
                  "Statement: [{Action: "
                      + value
                      + ", Resource: !Ref ReadResources}, {Action: \"*\", Resource: \"*\"}]")),
          value);
    }
  }

  @Test
  void yamlCommentsAndNestedOrTaggedStarsDoNotProveAWildcard() {
    for (var value :
        List.of(
            "read # , \"*\"]",
            "# , \"*\"]",
            "[\"*\"]]",
            "{key: \"*\"}]",
            "!Ref \"*\"]",
            "!Ref \"read, \\\"*\\\"\"]",
            "&read \"*\"]",
            "'read, ''*'']",
            "https://example.com/docs]")) {
      assertTrue(
          scanNew("p.yaml", "Statement:", "  Action: [" + value, "  Resource: [\"*\"]").isEmpty(),
          value);
    }
  }

  @Test
  void jsonDoesNotAcquireTerraformCommentTrivia() {
    for (var value :
        List.of(
            "/* comment */ \"*\"",
            "\"*\" /* comment */",
            "[/* comment */ \"*\"]",
            "[\"read\", /* comment */ \"*\"]",
            "[\"*\" /* comment */]")) {
      assertTrue(
          scanNew("p.json", "{", "  \"Action\": " + value + ",", "  \"Resource\": \"*\"", "}")
              .isEmpty(),
          value);
    }
  }

  @Test
  void terraformCompleteCommentTriviaCountsButUnclosedCommentsDoNot() {
    assertEquals(
        List.of(SecurityRule.IAM_WILDCARD),
        rules(
            scanNew(
                "iam.tf",
                "statement {",
                "  actions = /* before */ \"*\" /* after */",
                "  resources = [\"*\"]",
                "}")));
    for (var value :
        List.of(
            "/* unclosed \"*\"",
            "\"*\" /* unclosed",
            "[/* unclosed \"*\"]",
            "[read # , \"*\"]",
            "[read // , \"*\"]")) {
      assertTrue(
          scanNew("iam.tf", "statement {", "  actions = " + value, "  resources = [\"*\"]", "}")
              .isEmpty(),
          value);
    }
  }

  @Test
  void yamlFlowAndTaggedNodesKeepTheirInternalDelimitersOpaque() {
    for (var value :
        List.of(
            "{\"key\":\"read, name\", other: [read, write]}",
            "{key:, other: read}",
            "!<tag:example.com,2026:read> \"get, put\"",
            "!read",
            "{key:}")) {
      assertEquals(
          List.of(SecurityRule.IAM_WILDCARD),
          rules(
              scanNew(
                  "p.yaml",
                  "Statement:",
                  "  Action: [" + value + ", \"*\"]",
                  "  Resource: [\"*\"]")),
          value);
    }
    assertEquals(
        List.of(SecurityRule.IAM_WILDCARD),
        rules(scanNew("p.yaml", "Statement:", "  Action: '*'", "  Resource: '*'")));
    for (var value :
        List.of(
            "plain[read], \"*\"]",
            "!<unterminated",
            "!read",
            "{key: \"*\"]",
            "\"unterminated",
            "'unterminated",
            "\"escape\\",
            "'path\\",
            "read:",
            "")) {
      assertTrue(
          scanNew("p.yaml", "Statement:", "  Action: [" + value, "  Resource: [\"*\"]").isEmpty(),
          value);
    }
    assertTrue(scanNew("p.yaml", "Statement:", "  Action:", "  Resource: '*'").isEmpty());
    assertTrue(scanNew("p.yaml", "Statement:", "  Action: read:", "  Resource: '*'").isEmpty());
  }

  @Test
  void aWildcardAfterManyOpaqueElementsIsReported() {
    assertEquals(
        List.of(SecurityRule.IAM_WILDCARD),
        rules(
            scanNew(
                "iam.tf",
                "statement {",
                "  actions = [" + "format(\"s3:%s\", \"GetObject\"), ".repeat(2000) + "\"*\"]",
                "  resources = [\"*\"]",
                "}")));
  }

  @Test
  void aWildcardInsideAnOpaqueElementDoesNotProveAWildcardAction() {
    for (var actions :
        List.of(
            "[local.actions[\"*\"]]",
            "[format(\"s3:%s\", \"*\") ]",
            "[[\"*\"]]",
            "[{ key = \"*\" }]",
            "[var.extra_action, \"s3:GetObject\"]",
            "[var.extra_action /* \"*\", comment */]")) {
      assertTrue(
          scanNew("iam.tf", "statement {", "  actions = " + actions, "  resources = [\"*\"]", "}")
              .isEmpty(),
          actions);
    }
  }

  @Test
  void aListWithoutABareWildcardIsNotReported() {
    for (var actions :
        List.of(
            "[\"s3:GetObject\", \"s3:PutObject\"]",
            "[\"s3:GetObject\", \"s3:*\"]",
            "[\"s3:GetObject\", \"*:Get\"]")) {
      assertTrue(
          scanNew("p.json", "{", "  \"Action\": " + actions + ",", "  \"Resource\": \"*\"", "}")
              .isEmpty(),
          actions);
    }
    assertTrue(
        scanNew(
                "p.json",
                "{",
                "  \"Action\": [\"s3:GetObject\", \"*\"],",
                "  \"Resource\": [\"arn:aws:s3:::logs/*\"]",
                "}")
            .isEmpty());
  }

  @Test
  void theWildcardListMatchStaysLinearOnAdversarialLines() {
    var lines =
        List.of(
            "  \"Action\": [" + "\"s3:GetObject\", ".repeat(500) + "\"s3:PutObject\"",
            "  \"Action\": [" + "\"*x\", ".repeat(500),
            "  \"Action\": [" + "\"" + "a".repeat(5000),
            "  \"Action\": [" + "\"a\" ,  ".repeat(500) + "\"*\" x");
    assertTimeoutPreemptively(
        Duration.ofSeconds(5),
        () -> {
          for (int i = 0; i < 20; i++) {
            for (var line : lines) {
              assertTrue(scanNew("p.json", line, "  \"Resource\": \"*\"").isEmpty(), line);
            }
          }
        });
  }

  // --- Kubernetes ---

  @Test
  void privilegedContainersAndHostNamespaces() {
    assertEquals(
        List.of(SecurityRule.PRIVILEGED_CONTAINER),
        rules(scanNew("deploy.yaml", "          privileged: true")));
    assertEquals(
        List.of(SecurityRule.HOST_NAMESPACE, SecurityRule.HOST_NAMESPACE),
        rules(scanNew("pod.yml", "  hostNetwork: true", "  hostPID: true")));
    assertEquals(
        List.of(SecurityRule.PRIVILEGED_CONTAINER, SecurityRule.HOST_NAMESPACE),
        rules(scanNew("pod.yaml", "  privileged: True", "  hostPID: TRUE")));
    assertEquals(
        List.of(SecurityRule.PRIVILEGED_CONTAINER, SecurityRule.HOST_NAMESPACE),
        rules(scanNew("pod.yaml", "  privileged: yes", "  hostNetwork: On")));
    assertTrue(scanNew("pod.yaml", "  privileged: only-in-tests").isEmpty());
    assertTrue(scanNew("deploy.yaml", "          privileged: false").isEmpty());
    assertTrue(scanNew("deploy.yaml", "          allowPrivilegeEscalation: false").isEmpty());
    assertTrue(scanNew("main.tf", "  privileged = true").isEmpty());
  }

  // --- Dockerfile USER root ---

  @Test
  void aNewDockerfileEndingAsRootIsReported() {
    var hits = scanNew("Dockerfile", "FROM alpine:3.20", "RUN apk add curl", "USER root");
    assertEquals(List.of(SecurityRule.ROOT_USER), rules(hits));
    assertEquals(3, hits.get(0).line());
    assertEquals(1, scanNew("docker/api.dockerfile", "FROM x", "USER 0:0").size());
  }

  @Test
  void rootFollowedByALaterUserOrStageIsNotReported() {
    assertTrue(scanNew("Dockerfile", "FROM x", "USER root", "RUN make", "USER app").isEmpty());
    assertTrue(scanNew("Dockerfile", "FROM x AS build", "USER root", "FROM y").isEmpty());
    assertTrue(scanNew("Dockerfile", "FROM x", "USER rootless").isEmpty());
    assertTrue(scanNew("Dockerfile.md", "FROM x", "USER root").isEmpty());
  }

  @Test
  void aModifiedDockerfileIsReportedOnlyWhenTheLastHunkReachesTheEndOfTheFile() {
    var atEnd = PatchLines.parse("@@ -10,2 +10,3 @@\n RUN make\n+USER root\n CMD [\"app\"]\n");
    assertEquals(1, IacScanner.scan("Dockerfile", atEnd, false).size());

    var beforeMore =
        PatchLines.parse("@@ -10,4 +10,5 @@\n RUN make\n+USER root\n RUN a\n RUN b\n RUN c\n");
    assertTrue(IacScanner.scan("Dockerfile", beforeMore, false).isEmpty());

    var earlierHunk =
        PatchLines.parse(
            "@@ -2,2 +2,3 @@\n FROM x\n+USER root\n RUN a\n@@ -20,1 +21,1 @@\n-CMD a\n+CMD b\n");
    assertTrue(IacScanner.scan("Dockerfile", earlierHunk, false).isEmpty());

    // A last hunk that only removes lines is still the last hunk.
    var removalOnlyLast =
        patch("@@ -10,2 +10,3 @@", " FROM x", "+USER root", "@@ -50,1 +50,0 @@", "-CMD a");
    assertTrue(IacScanner.scan("Dockerfile", removalOnlyLast, false).isEmpty());
  }

  // --- Terraform encryption ---

  @Test
  void encryptionTurnedOffInTerraform() {
    assertEquals(
        List.of(SecurityRule.UNENCRYPTED_STORAGE), rules(scanNew("ebs.tf", "  encrypted = false")));
    assertEquals(1, scanNew("rds.tf", "  storage_encrypted = false").size());
    assertTrue(scanNew("ebs.tf", "  encrypted = true").isEmpty());
    assertTrue(scanNew("values.yaml", "encrypted = false").isEmpty());
  }

  @Test
  void sourceFilesAreNotScannedAndContextLinesAreNotReported() {
    assertTrue(scanNew("App.java", "String acl = \"public-read\";").isEmpty());
    var context = PatchLines.parse("@@ -1,1 +1,2 @@\n   privileged: true\n+  image: x\n");
    assertTrue(IacScanner.scan("pod.yaml", context, false).isEmpty());
  }

  /** A letter under more combining marks than any written text stacks on one. */
  private static final String MARKS = "a" + "\u0301".repeat(60_000);

  @Test
  void aLongRunOfCombiningMarksIsNotReadAgainFromEachOfItsMarks() {
    var hits =
        assertTimeoutPreemptively(
            Duration.ofSeconds(10),
            () ->
                scanNew(
                    "s3.tf",
                    "  bucket = \"" + MARKS + "\"",
                    "  acl = \"public-read\" # " + MARKS,
                    MARKS + " acl = \"public-read\"",
                    MARKS + "acl = \"public-read\""));

    assertEquals(List.of(SecurityRule.PUBLIC_BUCKET, SecurityRule.PUBLIC_BUCKET), rules(hits));
    assertEquals(List.of(2, 3), hits.stream().map(IacScanner.Hit::line).toList());
    assertEquals(
        MARKS + " acl = \"public-read\"", hits.get(1).text(), "a hit keeps the line as it stands");
  }

  @Test
  void theLinesAroundAnAddedOneAreReadTheSameWay() {
    var hits =
        assertTimeoutPreemptively(
            Duration.ofSeconds(10),
            () ->
                scanNew(
                    "infra/sg.tf",
                    "resource \"aws_security_group\" \"bastion\" {",
                    "  ingress {",
                    "    description = \"" + MARKS + "\"",
                    "    from_port   = 22",
                    "    to_port     = 22",
                    "    cidr_blocks = [\"0.0.0.0/0\"]",
                    "  }",
                    "}"));

    assertEquals(List.of(SecurityRule.OPEN_ADMIN_PORT), rules(hits));
  }

  /** A minified file is one long line: it is read whole, and what it holds is still reported. */
  @Test
  void aRiskySettingOnALongOrdinaryLineIsStillReported() {
    var filler = "\"Tags\":[{\"Key\":\"team\",\"Value\":\"blood bank\"}],".repeat(10_000);
    var line = "{\"Properties\":{" + filler + "\"AccessControl\":\"PublicRead\"}}";

    var hits =
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> scanNew("bucket.json", line));

    assertEquals(List.of(SecurityRule.PUBLIC_BUCKET), rules(hits));
  }
}
