# Changelog

## Non publié

- **Serveurs MCP : boutons d'action** : chaque serveur de la fenêtre a ses boutons sur sa carte, sans la déplier : « Reconnecter » (ou « Réessayer » en cas d'échec), « Désactiver » et « Activer » pour un serveur désactivé, « Se connecter » quand une authentification manque (ouvre les connecteurs de claude.ai, ou copie `/mcp` pour les autres). Un bouton « Reconnecter tous les serveurs » est ajouté à l'en-tête ; pendant une action, seule la carte concernée passe en « Vérification » puis son statut est relu (`claude mcp get`) : le reste de la liste n'est ni rechargé ni revérifié. Nouveau statut « Désactivé ». Activer ou désactiver est mémorisé par la CLI pour le projet et pris en compte dès le prochain message

- **Message épinglé** : la barre n'apparaît que lorsque le message est sorti (en tout ou partie) de la zone visible de la conversation ; tant qu'on le voit dans la conversation, elle disparaît au lieu de le répéter

- **Historique de saisie** : une fois un message rappelé avec ↑ / ↓, les flèches enchaînent directement les messages, même s'il fait plusieurs lignes (avant, il fallait remonter ligne à ligne dans le message avant de pouvoir atteindre le précédent) ; déplacer le curseur ou modifier le texte rend les flèches à l'édition

- **Recherche dans la conversation** : une vraie barre de recherche remplace la boîte de dialogue. Elle affiche le nombre d'occurrences (« 2/7 »), met en avant l'occurrence courante (orange) parmi les autres (jaune), et navigue avec Entrée / Maj+Entrée ou les boutons précédent / suivant ; Échap la ferme ; le champ natif de l'IDE (loupe, croix) passe en rouge quand rien n'est trouvé, F3 / Maj+F3 naviguent aussi, et une case « Respecter la casse » est disponible. Ctrl+F l'ouvre depuis n'importe où dans la fenêtre (le texte sélectionné dans la conversation est repris)

## 0.9.11

- **Protection de quota** : active un verrouillage automatique quand le quota 5 h ou hebdomadaire est épuisé ; la réponse en cours s'arrête et les nouveaux envois sont bloqués. Avec la reprise automatique, la conversation repart au reset du quota sans désactiver la protection.
- **Icône de protection** : bouclier natif assorti aux icônes de l'IDE.

## 0.9.10

- **Message épinglé** : replié, il montre ses 3 premières lignes avec leurs retours à la ligne au lieu d'une seule ligne aplatie
- **File d'attente** : l'aperçu du dernier message en attente garde aussi ses retours à la ligne (3 lignes)
- **Message de l'utilisateur** : dans la conversation, il s'affiche tel que saisi (retours à la ligne et indentation conservés) au lieu d'être passé au rendu Markdown

## 0.9.9

- **Refus automatiques expliqués** : quand une règle deny des réglages (ou le mode « Sans demande ») refuse un outil, la carte l'explique au lieu d'afficher le seul message de la CLI
- **Fichiers modifiés** : un `git pull`, un changement de branche, un merge, un rebase ou toute autre commande git qui réécrit l'arbre de travail n'est plus comptée comme un travail de Claude

## 0.9.8

- **Lien vers une conversation** : `jetbrains://<produit>/claude-chat/<session>[?cwd=<dossier>]` (par exemple `idea jetbrains://idea/claude-chat/<session>`) sélectionne l'onglet qui porte cette session, ou la charge dans un nouvel onglet si elle n'est pas ouverte, et ramène la fenêtre du projet au premier plan. Sert aux outils externes qui veulent montrer une conversation précise

## 0.9.7

- **`/mcp reconnect|enable|disable <serveur>`** : fonctionne enfin (la CLI refusait ces actions comme commande hors terminal). Le plugin utilise les requêtes de contrôle équivalentes : activer ou désactiver un serveur est mémorisé par la CLI pour le projet et pris en compte dès le prochain message ; une erreur (serveur inconnu…) s'affiche dans la conversation

## 0.9.6

- **Commandes `/` de la CLI** : la réponse des commandes locales (`/context`, `/cost`, `/usage`, `/help`…) s'affiche enfin dans la conversation ; elle était perdue, d'où l'impression que « rien ne se passe »
- **Commandes gérées par le plugin** : `/mcp` ouvre l'écran des serveurs MCP, `/clear` démarre une nouvelle conversation, `/model <nom>` et `/effort <niveau>` règlent les sélecteurs du plugin (la CLI ne les appliquait qu'à un processus relancé à chaque message)
- **Suggestions d'arguments** : après `/model `, `/effort `, `/mcp ` (actions, puis serveurs configurés) et `/advisor `, la complétion propose les valeurs possibles

## 0.9.5

- **Fichiers modifiés par Claude** : moins de bruit. Les fichiers écrits dans un dossier temporaire (`/tmp`, scratchpad de Claude), dans `.claude/worktrees` ou dans un dossier généré (`build`, `node_modules`…) ne sont plus listés, et les worktrees ne sont plus parcourus par la détection des changements faits par les commandes

## 0.9.4

- **Arrêt de la CLI** : quand le processus `claude` s'arrête sans résultat, le message d'erreur de la CLI (stderr) est maintenant toujours affiché, au lieu d'un message générique si sa lecture n'était pas terminée

## 0.9.3

- **Fichiers modifiés par Claude** : la fenêtre n'a plus de bouton « Effacer la liste » ; chaque fichier a sa case à cocher (comme la fenêtre « Rollback » d'IntelliJ) et « Rollback » remet les fichiers cochés dans leur état d'avant Claude (les fichiers créés par Claude sont supprimés si la case « Supprimer les fichiers créés par Claude » est cochée). Le bouton est grisé quand rien n'est coché ; « Ouvrir le fichier » ouvre le fichier sélectionné dans l'éditeur

## 0.9.2

- **Images dans la conversation** : un chemin d'image existant cité par Claude (texte, code en ligne, carte d'outil comme `Read`) s'affiche en miniature (160 × 110 px au plus, jamais agrandie) au lieu d'un lien ; un clic l'ouvre. Les images que vous joignez apparaissent aussi en petites miniatures (110 × 80 px, 6 au plus, sur une ligne) dans votre message, y compris à la reprise d'une session
- **Utilisation de Claude** : une jauge colorée (verte, orange dès 60 %, rouge dès 85 %) sous chaque quota (session de 5 h, semaine) montre d'un coup d'œil le pourcentage utilisé
- **Pastille « Aller en bas »** : quand on est remonté dans la conversation, une pastille flottante ramène au dernier message et réactive le suivi automatique
- **Zone de saisie** : la pastille « fichiers modifiés » sort de la carte de saisie et se place au-dessus ; la suggestion du message suivant devient le texte par défaut du champ vide (Tab l'insère, et elle reste visible quand le champ a le focus), ce qui évite la mise en page bancale quand on colle une image

## 0.9.1

- **Message épinglé** : une fois déplié, sa première ligne n'apparaît plus deux fois (le libellé affiche « Votre message », le texte complet est en dessous)
- **Constantes et prompts communs** avec l'extension VS Code (modes de permission, prompts `/explain`, `/fix`…, seuils) lus depuis une source unique, et vecteurs de test partagés entre les deux projets ; le délai de péremption de la mesure des quotas reste de 30 min

## 0.9.0

- **Haut de la zone de saisie plus compact** : les fichiers modifiés par Claude et la suggestion du message suivant tiennent sur une seule rangée de pastilles alignées à gauche (même style que les pièces jointes), au lieu de deux lignes centrées empilées ; chaque pastille a sa croix (oublier les modifications, ignorer la suggestion)
- **Fichiers modifiés par Claude** : une ligne au-dessus du champ de saisie (et un bouton de la barre d'outils) indique combien de fichiers Claude a modifiés dans la conversation (+lignes ajoutées −retirées) ; un clic ouvre l'arbre des changements de l'IDE, dont chaque fichier s'ouvre dans l'outil de comparaison de l'IDE (état avant Claude contre état actuel, navigation d'un fichier au suivant). Sont comptés les fichiers modifiés directement par Claude comme ceux touchés par une commande (Bash, sous-agent, outil MCP) ; rien ne dépend de git (commit automatique, fichier non versionné ou ignoré : sans effet) et vos propres modifications n'apparaissent pas
- **Titres de session à jour** : l'onglet prend le titre généré par la CLI quelques secondes après la réponse (au lieu de garder le début du premier message jusqu'au rechargement) ; un titre donné côté CLI (`/rename`, `--name`) est repris dans la liste des sessions, et renommer un onglet renomme aussi la session côté CLI (visible dans `claude --resume`)
- **Suggestion du message suivant** : après une réponse, la CLI propose ce que vous écrirez probablement ensuite ; une ligne au-dessus du champ de saisie l'affiche, un clic (ou Tab dans le champ vide) l'insère. Désactivable dans les réglages (une petite requête en plus par réponse, environ 10 % de coût)
- **Mode de permission appliqué tout de suite** : changer le mode (Demander, Modifs auto, Plan…) pendant que Claude travaille prend effet immédiatement, sans attendre le message suivant (sauf « Tout autoriser », que la CLI n'autorise pas en cours de session)
- **Votre message épinglé en haut** : une ligne discrète reste visible au-dessus de la conversation, un clic l'affiche en entier. Si votre dernier message ne fait que demander de reprendre (« continue », « reprends là où tu t'étais arrêté », « recommence »…), c'est le message précédent, celui qui contient la tâche, qui est épinglé (repéré par ↻)
- **Détail du contexte** : un clic sur l'anneau de contexte affiche la répartition mesurée par la CLI (prompt système, outils, skills, messages…, détail des messages, seuil de compaction automatique). Mesure exacte via le processus de la conversation, sinon estimation hors serveurs MCP
- **Modèles et niveaux d'effort lus depuis la CLI** : le menu du modèle propose ceux que la CLI annonce (nouveaux modèles, noms, descriptions en info-bulle, versions précédentes regroupées à part), et seuls les efforts acceptés par le modèle choisi sont proposés ; la liste figée ne sert plus que de secours
- **Confirmation avant d'interrompre Claude** : fermer l'onglet, démarrer une nouvelle conversation ou charger une autre session pendant qu'il répond demande confirmation (et prévient des messages en attente qui seraient perdus)
- **Icône « recommencer »** pour la nouvelle conversation de l'onglet, avec une info-bulle explicite : le « + » reste réservé au nouvel onglet
- **Durée de la réponse** : la barre de statut affiche « réponse en 1 min 23 s » une fois la réponse terminée (elle ne reste plus figée sur « Réponse en cours »)
- **Historique de saisie** : ↑ sur la première ligne du champ rappelle les messages envoyés, ↓ sur la dernière redescend jusqu'au brouillon
- **Liens vers les images** : les chemins d'images cités dans les réponses (hors blocs de code) s'ouvrent dans l'éditeur s'ils existent
- **Rendu plus fluide** : le HTML de chaque message est mis en cache, seule la réponse en cours est recalculée ; l'existence des fichiers cités est mise en cache, le rafraîchissement des fichiers modifiés par Claude est regroupé (et ciblé sur le fichier édité), la recherche `@` est débouncée et hors du thread de l'IDE
- **Liste des sessions plus rapide** : titres mis en cache, une seule lecture de date par fichier ; `session-meta.json` est écrit de façon atomique et lu sans planter s'il est incomplet
- **Accès à distance** : le code d'appairage expire après 5 minutes et est révoqué après 5 essais erronés ; une mention `@` reçue du téléphone ne peut plus joindre un fichier hors du projet
- Un événement illisible de la CLI est ignoré (et journalisé) au lieu d'interrompre toute la réponse
- Intégration continue GitHub et `make compat` (vérification de compatibilité avec les IDE récents)

## 0.8.4

- **Pièce jointe seule** : une image ou un fichier joint suffit pour envoyer un message (le bouton d'envoi s'active sans texte)
- **URLs cliquables** : les adresses écrites dans les réponses de Claude s'ouvrent dans le navigateur
- **Plus d'ascenseur horizontal** parasite : les blocs de code passent à la ligne au lieu d'élargir tout le panneau
- **Copier au survol** : un bouton apparaît sur les blocs de code et les citations pour copier leur contenu seul ; le bouton « Copier la dernière réponse » de la barre d'outils est supprimé
- Sablier animé pendant que Claude répond

## 0.8.3

- **Collage d'images** : Ctrl+V / Maj+Inser et le glisser-déposer passent maintenant par un `TransferHandler` et un raccourci dédiés (le collage ne passait pas par `paste()` dans l'IDE) ; les fichiers copiés depuis un gestionnaire de fichiers sont aussi joints. Du texte copié avec une image (tableur, page web) reste collé comme texte
- Ctrl+V / Maj+Inser sont interceptés au niveau de la file d'événements de l'IDE quand le champ de saisie a le focus : l'IDE les traitait avant le composant, d'où le collage d'image qui ne faisait rien
- Collage d'image sous Wayland : si `imageFlavor` n'est pas fourni, l'image est lue depuis les formats `image/png`, `image/jpeg`… du presse-papiers ; les formats disponibles sont journalisés (« Collage (…) : formats du presse-papiers ») pour le diagnostic
- **Aperçu des pièces jointes** : miniatures des images (clic pour agrandir), pastilles pour les fichiers, retrait pièce par pièce (×) au lieu de la simple liste de noms

- Suppression de la case « Autoriser la télémétrie » des réglages : elle n'était lue par aucun code et ne déclenchait aucun envoi

## 0.8.2

- **Serveurs MCP prêts avant l'envoi** : la CLI démarre ses serveurs MCP en tâche de fond, et au premier message ceux encore « pending » n'avaient pas d'outils (Claude les croyait déconnectés, par exemple SonarQube). Le plugin attend maintenant leur connexion (15 s max, requête `mcp_status`) avant d'envoyer, et affiche une notice si un serveur est en échec ou toujours en attente
- Les processus utilitaires (liste des commandes `/`, mesure du quota) ne démarrent plus les serveurs MCP de l'utilisateur

## 0.8.1

- **Permissions « Stream closed » (suite)** : la CLI peut reprendre du travail après un `result` (tâche de fond, message empilé). Le plugin garde alors l'entrée ouverte (fermeture seulement après 3 min de silence), repasse en « en cours » et affiche normalement les demandes de permission, au lieu de les perdre. Le processus d'un tour terminé est arrêté dès qu'un nouveau message est envoyé

## 0.8.0

- Icône du plugin (clair et sombre) pour le Marketplace et la fenêtre des plugins

- **Permissions « Stream closed »** : l'entrée de la CLI n'est plus fermée dès la fin d'un tour mais quand elle est silencieuse (1,5 s, plafond 2 min), pour ne plus faire échouer les permissions d'un travail qui continue. Une permission demandée après la fin du tour est refusée avec un message clair (et une notice dans le panneau) ; les événements tardifs sont journalisés dans `idea.log`

- **Auto-complétion de `/`** : popup flottant au niveau du curseur, navigation ↑/↓, Entrée ou Tab pour valider, Échap pour fermer. Les commandes viennent de la CLI (requête `initialize`, sans appel au modèle), regroupées par catégorie, avec descriptions en français pour les commandes connues ; les raccourcis du plugin passent en premier
- Même popup pour les mentions `@fichier` : liste préchargée à l'ouverture, dossiers cachés et fichiers ignorés exclus, fichiers ouverts puis récents proposés pour un `@` seul

## 0.7.0

- **Ouverture du panneau plus rapide** : les actions de la barre d'outils et des menus se rafraîchissent hors du thread d'interface (`ActionUpdateThread.BGT`) (l'IDE signalait jusqu'à plusieurs secondes d'attente de ce thread au démarrage)
- Dépôt de mises à jour du plugin (`updatePlugins.xml`) pour que l'IDE identifie l'origine du plugin ; `make repo` le régénère
- Construction du plugin indépendante d'un second IDE (index de recherche des réglages désactivé), même quand `make run` est ouvert
- **Serveurs MCP** : nouvelle fenêtre (liste groupée par portée Utilisateur / Projet / Local / claude.ai, badges de statut « Connecté », « Authentification requise », « Échec », détails dépliables avec secrets masqués, recherche, actualisation) et fenêtre « Ajouter un serveur MCP » (nom facultatif, portée, configuration JSON `mcpServers` ou d'un seul serveur). S'appuie sur `claude mcp list / add-json / remove` ; remplace l'ancien tableau des réglages

## 0.6.0

- Écran d'accueil à chaque nouvel onglet : portrait (ressource `images/avatar.png`, remplaçable) et astuces qui tournent
- Transcript plus lisible : « Vous » et « Claude » en gras et en couleur, barre d'accent, modèle affiché à côté de Claude
- Pièces jointes **vidéo** (mp4, mov, webm, mkv, avi…) : images extraites avec ffmpeg et envoyées à Claude avec les instants (la piste audio n'est pas transmise)
- Zone de saisie refondue : carte à bordure d'accent, « + », permissions, fichier courant (cliquable), modèle/effort, anneau de contexte, bouton d'envoi rond avec menu « Mettre en file d'attente / Préciser l'exécution en cours »
- **Préciser** une réponse en cours : le message est injecté au prochain point d'arrêt de Claude, sans l'interrompre (Ctrl+Entrée ou menu du bouton)
- File d'attente visible : le dernier message empilé s'affiche, un clic ouvre le détail de tous (ordre, suppression, envoi immédiat en précision)

## 0.5.0 — première release

Réécriture complète : le plugin pilote désormais la CLI `claude` (plus de clé API).

- Conversation en streaming (`claude -p`, stream-json), réflexion et cartes d'outils, interruption (Échap)
- Approbation des actions (autoriser / refuser / tout autoriser), plans et questions de Claude dans le panneau
- Diff IntelliJ modifiable avant d'accepter une modification ; rechargement des fichiers modifiés
- Sessions de la CLI : liste paginée, reprise, renommage, archivage, suppression ; onglets multiples fermables ; fork
- Contexte de l'éditeur (fichier / sélection), mentions `@fichier`, images (fichier ou presse-papiers), recherche dans la conversation
- Modèles avec numéro de version, effort, mode de permission ; message de commit généré
- Quotas : batterie 5 h (vert ≥ 50 %, orange ≥ 20 %, rouge) avec détail 5 h / 7 j, mesure automatique, bouton Actualiser
- Reprise automatique quand le quota est rempli (délai réglable, 2 min par défaut)
- Déblocage à distance via Telegram (appairage, boutons, réponse libre, échange bidirectionnel), par conversation
- Serveurs MCP supplémentaires, mise à jour de la CLI depuis les réglages

Prérequis : IntelliJ IDEA ≥ 2024.3, JDK 21, CLI `claude` connectée.
