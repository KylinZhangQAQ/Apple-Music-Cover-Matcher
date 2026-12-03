# Third-Party Notices

Apple Music Cover Matcher is licensed under the Apache License, Version 2.0.
This project bundles or depends on the following third-party open-source projects:

## Bundled Data Resources

### OpenCC (Open Chinese Convert) Dictionaries
- **Source**: https://github.com/BYVoid/OpenCC
- **License**: Apache License 2.0
- **Files**: `src/main/resources/opencc/` (`TSCharacters.txt`, `TSPhrases.txt`, `TWVariants.txt`, `TWVariantsRevPhrases.txt`, `HKVariants.txt`, `HKVariantsRevPhrases.txt`)
- **Usage**: Used locally for Traditional/Simplified Chinese and Taiwan/Hong Kong variant normalization during album metadata matching.

## Key Runtime & Build Dependencies

- **SPW Workshop API** (`com.github.Moriafly.spw-workshop-api:spw-workshop-api`) — https://github.com/Moriafly/spw-workshop-api
- **Salt UI** (`io.github.moriafly:salt-ui`) — https://github.com/Moriafly/SaltUI (Apache License 2.0)
- **kotlinx.serialization** (`org.jetbrains.kotlinx:kotlinx-serialization-json`) — Apache License 2.0
- **Xerial SQLite JDBC** (`org.xerial:sqlite-jdbc`) — Apache License 2.0
- **PF4J** (`org.pf4j:pf4j`) — Apache License 2.0
