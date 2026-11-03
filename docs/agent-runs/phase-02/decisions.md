Phase 2 decisions



Date: Oct 25, 2026.



1\. Spark module uses Scala 2.12. Source: Professor answered a student question saying Spark jobs may be written in Scala 2.12 while the project stays Scala 3, with core compiling for both, and that compatibility between versions should be a rule in prompts. Supporting fact: every Amazon EMR 7.x release lists Scala 2.12 for Spark (AWS EMR 7.x release guide, application versions table).

2\. Project stays Scala 3 except sparkAnalytics (2.12.18) and core, which is cross built for Scala 3.3.6 and 2.12.18. Code in core must compile on both, so no enum, given/using, opaque types, extension methods, top level definitions, or derives.

3\. JSON library: uPickle 4.1.0. Test framework: ScalaTest 3.2.19.

4\. sbt is pinned to 1.11.7, not 2.x.

5\. Warnings are not fatal (no -Werror).

6\. EMR release to be chosen later: 7.3.0 or newer, so Scala is 2.12.18. Spark and Hadoop patch versions must then be checked against it.

7\. I accepted three changes the agent made beyond my request: the sbt-projectmatrix plugin 0.11.0, removing contractTests' dependency on sparkAnalytics, and a rule that a module may depend only on a module built for the same Scala version.

8\. Known limits I accept: the build policy pin check compares values only, and the banned library lists are not complete.

9\. Still open: empty module folders are created by their owners in later phases; the guard sometimes blocks harmless commands that mention aws; Docker is not installed so the image tag is unchecked; the entity resolution jar bundles logback; Windows Spark tests may need winutils.



Instructor approval: the instructor approved using Scala 2.12 for the Spark analytics module because Amazon EMR releases ship Scala 2.12, with the shared core module built for both Scala 3 and Scala 2.12.

