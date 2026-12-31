# Consumer checks

A separate Spring Boot application that uses the **packaged** starter the way a customer does.
The unit tests of the library run with every optional dependency on the class path, so they
cannot notice that the starter fails to start without one of them. These checks can.

```bash
mvn install                                            # in the repository root: build the JAR
mvn -f consumer-checks/pom.xml verify                  # application without Actuator
mvn -f consumer-checks/pom.xml verify -Pmetrics        # with a Micrometer registry, but no Actuator
mvn -f consumer-checks/pom.xml verify -Pactuator       # with Actuator, which includes Micrometer
```

These runs use the Jackson version that the Spring Boot BOM manages. To run them as an application
that imports the Jackson BOM itself, for example with the version the starter declares:

```bash
mvn -f consumer-checks/pom.xml verify -Dapp.jackson.version=2.21.10
```

`JacksonTest` fails if Core, Annotations or Databind is not the expected version. With another
`-Dspring-boot.version`, pass the Jackson version its BOM manages as `-Dexpect.jackson`.

The read-only volume check needs a read-only view of a writable directory (Linux, root):

```bash
mkdir -p /tmp/marz-rw /tmp/marz-ro
sudo mount --bind /tmp/marz-rw /tmp/marz-ro && sudo mount -o remount,bind,ro /tmp/marz-ro
mvn -f consumer-checks/pom.xml verify -Dreadonly.source=/tmp/marz-rw -Dreadonly.mount=/tmp/marz-ro
```

Add `-Dmarz.version=...` to check a published version.

## Compile-time check

[`processor`](processor) is a separate build that compiles valid and invalid `@Marz` fields, with and
without the packaged annotation processor. It uses the Maven and Gradle setup of the main README:

```bash
consumer-checks/processor/check.sh maven 0.1.3
consumer-checks/processor/check.sh gradle 0.1.3         # needs Gradle on the PATH
```
