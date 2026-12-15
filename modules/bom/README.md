# jPOS-EE dependency platform

`org.jpos.ee:jposee-bom` manages the production library catalog, including shared
families needed by downstream applications. It does not add libraries to a
consumer and is not a BOM of all jPOS-EE modules. Test dependencies (`testlibs`)
and plugins are not exported. Legacy `junit*` aliases are also excluded.

## Gradle

```groovy
dependencies {
    implementation platform('org.jpos.ee:jposee-bom:3.0.3-SNAPSHOT')
    implementation 'org.apache.commons:commons-lang3'
    implementation 'io.agroal:agroal-api'
    implementation 'org.bouncycastle:bcpkix-jdk18on'
    implementation 'org.glassfish.jaxb:jaxb-runtime'
}
```

Use the jPOS snapshot repository (`https://jpos.org/maven`) for snapshots, and
Maven Central for released dependencies. The examples require a BOM publication
containing these constraints; an older cached snapshot may not contain them.
A Gradle catalog alias can omit its version when its consuming configuration
imports this platform. Import it in each independent module/configuration that
needs it; declaring it in a root application does not manage every subproject.

Custom tooling configurations need their own platform dependency:

```groovy
configurations {
    xjcTool { canBeConsumed = false; canBeResolved = true }
}
dependencies {
    xjcTool platform('org.jpos.ee:jposee-bom:3.0.3-SNAPSHOT')
    xjcTool 'org.glassfish.jaxb:jaxb-xjc'
}
```

Ordinary `platform()` constraints participate in conflict resolution: a higher
version requested elsewhere may win. They are not a lockfile. Use
`dependencyInsight` on the actual runtime/tool configuration to verify selection.
Do not export `enforcedPlatform()` merely to hide downstream conflicts.

## Maven

```xml
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>org.jpos.ee</groupId>
      <artifactId>jposee-bom</artifactId>
      <version>3.0.3-SNAPSHOT</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>
<dependencies>
  <dependency>
    <groupId>io.agroal</groupId>
    <artifactId>agroal-api</artifactId>
  </dependency>
</dependencies>
```

Maven dependency management does not automatically manage plugin dependencies.
Configure code-generation plugins separately. Maven and Gradle have different
conflict-resolution rules; inspect the resolved graph rather than assuming parity.

## Maintenance and verification

The generator uses the public version-catalog API, sorts by coordinates, collapses
identical aliases and fails on conflicting constraints for the same coordinate.
There are no implicit artifact-family wildcards. Add shared coordinates explicitly
in `gradle/libs.versions.toml`; keep application-only libraries downstream.

Agroal API/pool share one version. Bouncy Castle provider/PKIX/PG/util share one
version, aligned with jPOS when updated. JAXB runtime/XJC share an implementation
version **separate** from the JAXB API version. Adding a constraint here does not
upgrade dependencies of jPOS-EE modules unless they import/use that constraint.

Run with the repository's `.sdkmanrc` toolchain:

```
./gradlew :modules:bom:check
```

This verifies the generated POM and Gradle metadata against all catalog
constraints, and publishes only to `modules/bom/build/consumer-repository`.
An isolated Gradle consumer resolves versionless runtime dependencies and XJC
using Gradle metadata and again using only the Maven POM (metadata redirection
disabled). It also verifies that importing the BOM alone adds no jars. This is
not a Maven CLI test or a full MGL application compatibility test. Consumer
expectations are intentionally explicit: update them when managed versions change.
