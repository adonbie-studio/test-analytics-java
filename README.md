# test-analytics-live (Java)

Listeners live de Test Analytics pour JUnit 5 (JUnit Platform) et TestNG, découverts par
`ServiceLoader`, sans dépendance à l'exécution. Java 8 ou plus (testé de Java 8 à Java 27),
TestNG 7.5 ou plus. Licence MIT.

```xml
<dependency>
  <groupId>io.github.adonbie-studio</groupId>
  <artifactId>test-analytics-live</artifactId>
  <version>1.1.0</version>
  <scope>test</scope>
</dependency>
```

```bash
TEST_ANALYTICS_LIVE=1 TEST_ANALYTICS_URL=https://votre-instance TEST_ANALYTICS_API_KEY=ta_… mvn test
```

Sans `TEST_ANALYTICS_LIVE=1`, les listeners ne font rien. Le rapport Surefire final se dépose
avec la CLI (`pip install test-analytics-cli`). Guide complet : section « Intégration » de
votre instance.

## Ce qui est envoyé

- Par test : son identité (classe, méthode), son statut, sa durée, son numéro d'essai et
  l'identifiant de la JVM.
- Destinataire unique : `TEST_ANALYTICS_URL`. Aucune télémétrie. Une erreur de l'adaptateur ne
  fait jamais échouer les tests.

## Développement

```bash
mvn -B verify
```
