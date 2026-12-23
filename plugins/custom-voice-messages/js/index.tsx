import {
	AlertActionCreators,
	ToastActionCreators,
} from '@valenced/discord/actions'
import { Tokens } from '@valenced/discord/common/tokens'
import { Design } from '@valenced/discord/design'
import { Stores } from '@valenced/discord/flux'
import { getModuleWithImportedPath } from '@valenced/discord/utils/modules/finders'
import { callNativeMethod } from '@valenced/modules/native'
import { after } from '@valenced/patcher'
import { lookupGeneratedIconComponent } from '@valenced/utils/discord'
import { getErrorStack } from '@valenced/utils/error'
import { proxify } from '@valenced/utils/proxy'
import { useEffect, useRef, useState } from 'react'
import {
	Modal,
	Pressable,
	ScrollView,
	useWindowDimensions,
	View,
} from 'react-native'
import SettingsComponent from './settings'
import { DEFAULT_SETTINGS, normalizeSettings } from './shared'
import { sendVoiceMessage } from './upload'
import type {
	ComponentType,
	FC,
	MemoExoticComponent,
	ReactElement,
	ReactNode,
} from 'react'
import type { CustomVoiceMessagesSettings } from './shared'

type RosieToastVariant = 'default' | 'success' | 'critical' | 'warning' | 'info'

interface RosieToastInput {
	key?: string
	content: ReactNode
	subtitle?: ReactNode
	IconComponent?: ComponentType<any>
	iconColor?: string
	variant?: RosieToastVariant
	duration?: number
	onPress?: (id: string) => void
	closeOnPress?: boolean
}

interface RosieToastApi {
	show(input: RosieToastInput | string): string
	update(id: string, patch: Partial<RosieToastInput>): boolean
	close(id: string): void
}

const PLUGIN_ID = 'lisaexists.custom-voice-messages'
const MAX_VOICE_DURATION_SECS = 20 * 60

interface PickedAudio {
	uri: string
	displayName: string
	sizeBytes?: number | null
	durationSecs?: number | null
	mimeType?: string | null
	isCompatibleOpus?: boolean | null
}

interface PreparedAudio {
	uri: string
	filename: string
	mimeType: 'audio/ogg'
	size: number
	durationSecs: number
	waveform: string
}

interface ConversionProgress {
	stage?: unknown
	progress?: unknown
}

declare module '@valenced/modules/native' {
	interface NativeMethods {
		'lisaexists.custom-voice-messages.pickAudio': [[], PickedAudio | null]
		'lisaexists.custom-voice-messages.prepare': [
			[sourceUri: string, bitrate?: number],
			PreparedAudio,
		]
		'lisaexists.custom-voice-messages.cancelPrepare': [[], boolean]
		'lisaexists.custom-voice-messages.getPrepareProgress': [
			[],
			ConversionProgress | null,
		]
		'lisaexists.custom-voice-messages.cleanupPrepared': [[uri: string], null]
	}
}

const PROGRESS_TOAST_KEY = 'CUSTOM_VOICE_MESSAGES_PROGRESS'
const CANCEL_ALERT_KEY = 'CUSTOM_VOICE_MESSAGES_CANCEL_ALERT'
const CONVERSION_PROGRESS_POLL_MS = 200
const PROGRESS_HEARTBEAT_MS = 1_500
const FINAL_PROGRESS_TOAST_DURATION_MS = 3_200

interface ProgressToastOptions {
	title: string
	subtitle?: string
	variant?: RosieToastVariant
	durationMs?: number
	cancellable?: boolean
}

let activeProgressToastId: string | null = null
let getToastApi: () => RosieToastApi | undefined = () => undefined

type ConfirmationAction = 'send' | 'cancel' | 'repick'

interface SelectedChannelStore {
	getChannelId(): string | null | undefined
}

type MutableElement = {
	type: unknown
	props: { children?: ReactNode; [key: string]: unknown }
}

let reportPluginError: (error: unknown) => void = error =>
	console.error('[CustomVoiceMessages]', error)
let readPluginSettings: () => CustomVoiceMessagesSettings = () =>
	DEFAULT_SETTINGS
let requestVoiceMessageFlow: ((channelId: string) => boolean) | undefined
let activeFlowState: 'idle' | 'picking' | 'converting' | 'uploading' = 'idle'
let userCancelledConversion = false

export default plugin<{ jsonStorage: CustomVoiceMessagesSettings }>({
	jsonStorage: { load: true, default: DEFAULT_SETTINGS },

	start(api) {
		const { cleanup, jsonStorage, plugin } = api
		reportPluginError = error => plugin.reportError(error)
		readPluginSettings = () => normalizeSettings(jsonStorage.cache)
		getToastApi = () => {
			const scoped = (api as unknown as { toasts?: RosieToastApi }).toasts
			if (scoped && typeof scoped.show === 'function') return scoped
			const unscoped = (
				api.unscoped as unknown as { toasts?: RosieToastApi } | undefined
			)?.toasts
			return unscoped && typeof unscoped.show === 'function'
				? unscoped
				: undefined
		}
		cleanup(
			getModuleWithImportedPath<{ default: MemoExoticComponent<FC> }>(
				'modules/chat_input/native/action_buttons/ChatInputActions.tsx',
				({ default: ChatInputActions }) => {
					cleanup(
						after(ChatInputActions, 'type', tree => {
							const withVoiceMessageOption = addVoiceMessagePlusMenuOption(
								tree as ReactNode,
							)
							return addVoiceMessageModalHost(withVoiceMessageOption)
						}),
					)
				},
			),
			() => {
				dismissProgressToast()
				requestVoiceMessageFlow = undefined
				activeFlowState = 'idle'
				userCancelledConversion = false
				getToastApi = () => undefined
				readPluginSettings = () => DEFAULT_SETTINGS
				reportPluginError = error =>
					console.error('[CustomVoiceMessages]', error)
			},
		)
	},
	SettingsComponent,
})

function addVoiceMessageModalHost(tree: ReactNode): ReactElement {
	return (
		<>
			{tree}
			<VoiceMessageFlowHost key="lisaexists-custom-voice-message-flow-host" />
		</>
	)
}

function VoiceMessageFlowHost() {
	const { Button, Text } = Design
	const [confirmation, setConfirmation] = useState<PickedAudio | null>(null)
	const styles = useVoiceMessageModalStyles()
	const { width: viewportWidth } = useWindowDimensions()
	const busy = useRef(false)
	const pendingConfirmation = useRef<
		((action: ConfirmationAction) => void) | null
	>(null)
	const runFlowRef = useRef<(channelId: string) => boolean>(() => false)

	const finishConfirmation = (action: ConfirmationAction) => {
		const resolve = pendingConfirmation.current
		pendingConfirmation.current = null
		setConfirmation(null)
		resolve?.(action)
	}

	const confirmVoiceMessage = (
		audio: PickedAudio,
	): Promise<ConfirmationAction> =>
		new Promise(resolve => {
			pendingConfirmation.current = resolve
			setConfirmation(audio)
		})

	const runFlow = async (channelId: string) => {
		try {
			const settings = readPluginSettings()
			let picked: PickedAudio | null = null

			while (true) {
				activeFlowState = 'picking'
				picked = (await callNativeMethod(
					`${PLUGIN_ID}.pickAudio`,
					[],
				)) as PickedAudio | null
				if (!picked) return

				const exceedsLimit =
					typeof picked.durationSecs === 'number' &&
					Number.isFinite(picked.durationSecs) &&
					picked.durationSecs > MAX_VOICE_DURATION_SECS

				if (settings.skipConfirmation && !exceedsLimit) {
					break
				}

				const action = await confirmVoiceMessage(picked)
				if (action === 'cancel') return
				if (action === 'send') break
			}

			userCancelledConversion = false
			activeFlowState = 'converting'
			const startLabel = picked.isCompatibleOpus
				? 'Analyzing waveform…'
				: 'Converting audio…'
			showProgressToast({
				title: startLabel,
				subtitle: 'Tap to cancel',
				variant: 'default',
				durationMs: 0,
				cancellable: true,
			})

			const bitrateBps = settings.bitrateKbps * 1_000
			const prepared = await prepareAudioWithProgress(picked.uri, bitrateBps)

			// Discord's uploader owns the file once it has it: a failed message keeps Discord's own
			// retry, which needs the file, so it is only deleted after Discord has posted the message.
			// Leftovers are cleared by the converter's stale-file cleanup.
			let deleteFile = true
			let uploadHeartbeat: ReturnType<typeof setInterval> | undefined
			try {
				if (!prepared)
					throw new Error('The audio converter returned no prepared file.')
				validatePreparedAudio(prepared)
				activeFlowState = 'uploading'
				const showUploading = () =>
					showProgressToast({
						title: 'Uploading voice message…',
						subtitle: picked.displayName,
						variant: 'default',
						durationMs: 0,
						cancellable: false,
					})
				showUploading()
				uploadHeartbeat = setInterval(showUploading, PROGRESS_HEARTBEAT_MS)
				const delivery = sendVoiceMessage(channelId, prepared)
				deleteFile = false
				await delivery
				deleteFile = true
			} finally {
				if (uploadHeartbeat !== undefined) clearInterval(uploadHeartbeat)
				if (deleteFile && prepared && typeof prepared.uri === 'string') {
					await callNativeMethod(`${PLUGIN_ID}.cleanupPrepared`, [
						prepared.uri,
					]).catch(error => {
						reportPluginError(
							new Error(
								`Could not clean up the temporary converted audio file: ${getErrorStack(error)}`,
							),
						)
					})
				}
			}

			showProgressToast({
				title: 'Voice message sent',
				subtitle: picked.displayName,
				variant: 'success',
				durationMs: FINAL_PROGRESS_TOAST_DURATION_MS,
			})
		} catch (error) {
			if (isCancellationError(error)) {
				showProgressToast({
					title: 'Voice message cancelled',
					variant: 'info',
					durationMs: 2_400,
				})
			} else {
				reportPluginError(
					new Error(`Could not send voice message: ${getErrorStack(error)}`),
				)
				showProgressToast({
					title: 'Could not send voice message',
					subtitle: getErrorMessage(error),
					variant: 'critical',
					durationMs: 5_000,
				})
			}
		} finally {
			busy.current = false
			activeFlowState = 'idle'
			userCancelledConversion = false
		}
	}

	runFlowRef.current = channelId => {
		if (busy.current) return false
		busy.current = true
		void runFlow(channelId)
		return true
	}

	useEffect(() => {
		const handler = (channelId: string) => runFlowRef.current(channelId)
		requestVoiceMessageFlow = handler
		return () => {
			if (requestVoiceMessageFlow === handler)
				requestVoiceMessageFlow = undefined
			const resolve = pendingConfirmation.current
			pendingConfirmation.current = null
			resolve?.('cancel')
		}
	}, [])

	const settings = readPluginSettings()
	const useStackedActions = viewportWidth < 380
	const MicrophoneIcon = lookupGeneratedIconComponent('MicrophoneIcon')
	const exceedsLimit =
		typeof confirmation?.durationSecs === 'number' &&
		Number.isFinite(confirmation.durationSecs) &&
		confirmation.durationSecs > MAX_VOICE_DURATION_SECS
	const isDirectOpus = Boolean(confirmation?.isCompatibleOpus)
	const metadataSummary = confirmation ? formatAudioMetadata(confirmation) : ''
	const primaryButtonText = isDirectOpus
		? 'Send voice message'
		: 'Convert and send'

	return (
		<Modal
			animationType="fade"
			transparent
			statusBarTranslucent
			visible={confirmation !== null}
			onRequestClose={() => {
				if (confirmation !== null) finishConfirmation('cancel')
			}}
		>
			<Pressable
				style={styles.backdrop}
				onPress={() => {
					if (confirmation !== null) finishConfirmation('cancel')
				}}
				accessibilityRole="button"
				accessibilityLabel="Cancel voice message confirmation"
			>
				<Pressable style={styles.panel} onPress={() => {}}>
					<View style={styles.accentBar} />
					<ScrollView
						bounces={false}
						showsVerticalScrollIndicator={false}
						contentContainerStyle={styles.panelContent}
					>
						{confirmation !== null ? (
							<>
								<View style={styles.headerRow}>
									<View style={styles.iconTile}>
										{MicrophoneIcon ? (
											<MicrophoneIcon size="md" />
										) : (
											<Text
												variant="heading-lg/semibold"
												color="text-strong"
												style={styles.musicGlyph}
											>
												♫
											</Text>
										)}
									</View>
									<View style={styles.headerCopy}>
										<Text variant="heading-lg/semibold" color="text-strong">
											Send as a voice message?
										</Text>
										<Text variant="body-sm/normal" color="text-muted">
											{isDirectOpus
												? 'Ready to send directly as a native Discord voice message.'
												: 'Convert the selected audio and send it as a native Discord voice message.'}
										</Text>
									</View>
								</View>

								<Pressable
									style={({ pressed }) => [
										styles.fileCard,
										pressed ? styles.fileCardPressed : null,
									]}
									onPress={() => finishConfirmation('repick')}
									accessibilityRole="button"
									accessibilityLabel="Choose a different audio file"
								>
									<View style={styles.fileIconTile}>
										<Text
											variant="heading-lg/semibold"
											color="text-strong"
											style={styles.fileGlyph}
										>
											♫
										</Text>
									</View>
									<View style={styles.fileCopy}>
										<Text
											variant="body-md/semibold"
											color="text-strong"
											numberOfLines={2}
										>
											{confirmation.displayName}
										</Text>
										<Text variant="body-xs/normal" color="text-muted">
											{metadataSummary}
										</Text>
									</View>
									<View style={styles.changePill}>
										<Text variant="body-xs/medium" color="text-default">
											Change
										</Text>
									</View>
								</Pressable>

								<View style={styles.infoRow}>
									<View
										style={[
											styles.infoDot,
											exceedsLimit ? styles.infoDotError : null,
										]}
									/>
									<Text
										variant="body-sm/normal"
										color={
											exceedsLimit ? 'text-feedback-critical' : 'text-muted'
										}
										style={styles.infoText}
									>
										{exceedsLimit
											? "This audio exceeds Discord's 20-minute voice message limit."
											: isDirectOpus
												? 'Already mono 48 kHz Ogg Opus · sends without re-encoding.'
												: `Encoded to ${settings.bitrateKbps} kbps Opus · your original file is unchanged.`}
									</Text>
								</View>

								<View
									style={[
										styles.actions,
										useStackedActions && styles.actionsStacked,
									]}
								>
									<Button
										text="Cancel"
										variant="secondary"
										size="lg"
										style={
											useStackedActions
												? styles.actionButtonStacked
												: styles.actionButton
										}
										onPress={() => finishConfirmation('cancel')}
									/>
									<Button
										text={primaryButtonText}
										variant="primary"
										size="lg"
										disabled={exceedsLimit}
										style={
											useStackedActions
												? styles.actionButtonStacked
												: styles.actionButton
										}
										onPress={() => finishConfirmation('send')}
									/>
								</View>
							</>
						) : null}
					</ScrollView>
				</Pressable>
			</Pressable>
		</Modal>
	)
}

function getActiveChannelId(): string | undefined {
	const stores = Stores as unknown as Record<string, unknown>
	const selectedChannelStore = stores.SelectedChannelStore as
		| SelectedChannelStore
		| undefined
	const channelId = selectedChannelStore?.getChannelId?.()
	return typeof channelId === 'string' && channelId.length > 0
		? channelId
		: undefined
}

async function prepareAudioWithProgress(
	sourceUri: string,
	bitrateBps: number,
): Promise<PreparedAudio> {
	let active = true
	let lastStage = ''
	let lastPercent = -1
	let lastToastAt = 0
	let lastToastText = 'Preparing voice message…'
	let bridgeWarningShown = false

	const preparedPromise = callNativeMethod(`${PLUGIN_ID}.prepare`, [
		sourceUri,
		bitrateBps,
	]) as Promise<PreparedAudio>
	const heartbeat = setInterval(() => {
		if (!active || Date.now() - lastToastAt < PROGRESS_HEARTBEAT_MS) return
		showProgressToast({
			title: lastToastText,
			subtitle: 'Tap to cancel',
			variant: 'default',
			durationMs: 0,
			cancellable: true,
		})
		lastToastAt = Date.now()
	}, PROGRESS_HEARTBEAT_MS)

	const watcher = (async () => {
		while (active) {
			try {
				const state = (await callNativeMethod(
					`${PLUGIN_ID}.getPrepareProgress`,
					[],
				)) as ConversionProgress | null
				if (!active) break
				if (
					state &&
					typeof state.stage === 'string' &&
					state.stage.length > 0
				) {
					let percent: number | null = null
					if (
						typeof state.progress === 'number' &&
						Number.isFinite(state.progress)
					) {
						const fraction = Math.max(0, Math.min(1, state.progress))
						percent = Math.round(fraction * 100)
					}

					const stageChanged = state.stage !== lastStage
					const progressChanged = percent !== null && percent !== lastPercent
					if (stageChanged || progressChanged) {
						const progressText = percent === null ? '…' : ` · ${percent}%`
						lastToastText = formatProgressToastText(
							`${state.stage}${progressText}`,
						)
						showProgressToast({
							title: lastToastText,
							subtitle: 'Tap to cancel',
							variant: 'default',
							durationMs: 0,
							cancellable: true,
						})
						lastStage = state.stage
						if (percent !== null) lastPercent = percent
						lastToastAt = Date.now()
					}
				}
			} catch (error) {
				if (!bridgeWarningShown) {
					bridgeWarningShown = true
					console.warn(
						'[CustomVoiceMessages] Could not read conversion progress; conversion will continue without percentage updates.',
						getErrorStack(error),
					)
				}
			}

			if (active)
				await new Promise<void>(resolve =>
					setTimeout(resolve, CONVERSION_PROGRESS_POLL_MS),
				)
		}
	})()

	try {
		return await preparedPromise
	} finally {
		active = false
		clearInterval(heartbeat)
		await watcher
	}
}

function validatePreparedAudio(audio: PreparedAudio): void {
	if (
		!audio ||
		typeof audio.uri !== 'string' ||
		!/^(file|content):/i.test(audio.uri)
	) {
		throw new Error(
			'The audio converter did not return a readable local file URI.',
		)
	}
	if (
		typeof audio.filename !== 'string' ||
		!audio.filename.toLowerCase().endsWith('.ogg')
	) {
		throw new Error('The audio converter did not return an Ogg filename.')
	}
	if (audio.mimeType !== 'audio/ogg')
		throw new Error('The audio converter returned an unexpected content type.')
	if (!Number.isFinite(audio.size) || audio.size <= 0)
		throw new Error('The converted audio file is empty.')
	if (!Number.isFinite(audio.durationSecs) || audio.durationSecs <= 0)
		throw new Error('The audio duration is invalid.')
	if (typeof audio.waveform !== 'string' || audio.waveform.length === 0)
		throw new Error('The audio waveform is missing.')
}

type AttachmentPickerMenuItem = {
	label?: unknown
	IconComponent?: unknown
	action?: unknown
	[key: string]: unknown
}

let pickerMenuInjectionReported = false

/**
 * Add the voice-message entry to Discord's chat composer plus-button menu.
 * Its props.items entries have label, IconComponent, and action fields.
 */
function addVoiceMessagePlusMenuOption(tree: ReactNode): ReactNode {
	const items = findAttachmentPickerMenuItems(tree)
	if (!items) return tree

	if (items.some(isOurVoiceMessageMenuItem)) {
		if (!pickerMenuInjectionReported) {
			pickerMenuInjectionReported = true
			console.log(
				'[CustomVoiceMessages] Voice Message option is present in the plus-menu action list.',
			)
		}
		return tree
	}

	const MicrophoneIcon = lookupGeneratedIconComponent('MicrophoneIcon')
	if (!MicrophoneIcon) {
		console.warn(
			'[CustomVoiceMessages] MicrophoneIcon is not available in this Discord build; skipping the plus-menu item for this render.',
		)
		return tree
	}

	const voiceMessageItem: AttachmentPickerMenuItem = {
		label: 'Voice Message',
		IconComponent: MicrophoneIcon,
		action: () => startVoiceMessageFlow(getActiveChannelId()),
	}

	const fileIndex = items.findIndex(isFilePickerMenuItem)
	items.splice(
		fileIndex >= 0 ? fileIndex + 1 : items.length,
		0,
		voiceMessageItem,
	)
	if (!pickerMenuInjectionReported) {
		pickerMenuInjectionReported = true
		console.log(
			'[CustomVoiceMessages] Added Voice Message to the plus-menu action list.',
		)
	}
	return tree
}

function startVoiceMessageFlow(channelId: string | undefined): void {
	if (!channelId) {
		showStatusToast(
			'CUSTOM_VOICE_MESSAGES_NO_CHANNEL',
			'Open a channel before choosing Voice Message.',
			'critical',
		)
		return
	}

	const start = requestVoiceMessageFlow
	if (!start?.(channelId)) {
		if (activeFlowState === 'converting') {
			promptCancelConversion()
		} else {
			showStatusToast(
				'CUSTOM_VOICE_MESSAGES_BUSY',
				activeFlowState === 'uploading'
					? 'A voice message is currently uploading.'
					: 'A voice message is already being prepared.',
				'info',
			)
		}
	}
}

function promptCancelConversion(): void {
	try {
		const { AlertActionButton, AlertModal } = Design
		AlertActionCreators.openAlert(
			CANCEL_ALERT_KEY,
			<AlertModal
				title="Conversion in progress"
				content="A voice message is currently being converted. Do you want to cancel it?"
				actions={
					<>
						<AlertActionButton
							text="Cancel conversion"
							variant="destructive"
							onPress={() => {
								AlertActionCreators.dismissAlert(CANCEL_ALERT_KEY)
								userCancelledConversion = true
								void callNativeMethod(`${PLUGIN_ID}.cancelPrepare`, []).catch(
									() => {},
								)
							}}
						/>
						<AlertActionButton
							text="Keep converting"
							variant="secondary"
							onPress={() => AlertActionCreators.dismissAlert(CANCEL_ALERT_KEY)}
						/>
					</>
				}
			/>,
		)
	} catch {
		showStatusToast(
			'CUSTOM_VOICE_MESSAGES_BUSY',
			'A voice message is already being prepared. Try again when it finishes.',
			'critical',
		)
	}
}

function findAttachmentPickerMenuItems(
	value: unknown,
	depth = 0,
): AttachmentPickerMenuItem[] | undefined {
	if (depth > 40 || value == null || typeof value !== 'object') return undefined

	if (Array.isArray(value)) {
		for (const child of value) {
			const found = findAttachmentPickerMenuItems(child, depth + 1)
			if (found) return found
		}
		return undefined
	}

	const element = value as MutableElement
	const props = element.props
	const items = props?.items
	if (Array.isArray(items) && isAttachmentPickerItems(items, element.type)) {
		return items as AttachmentPickerMenuItem[]
	}

	return findAttachmentPickerMenuItems(props?.children, depth + 1)
}

function isAttachmentPickerItems(items: unknown[], hostType: unknown): boolean {
	const actionItems = items.filter(
		isAttachmentPickerMenuItem,
	) as AttachmentPickerMenuItem[]
	if (actionItems.length === 0) return false

	const hostName = iconComponentName(hostType)
	if (/context.?menu/i.test(hostName)) return true

	const iconScore = actionItems.filter(item => {
		const name = iconComponentName(item.IconComponent)
		return /camera|image|photo|poll|app|attach|thread|calendar|media|file|voice|microphone|gallery|upload|sticker|gif/i.test(
			name,
		)
	}).length

	const labelScore = actionItems.filter(item => {
		const label = normalizedLabel(item.label)
		return /camera|photos?|bilder|fotos|galerie|poll|umfrage|abstimmung|apps?|anwendungen|files?|dateien|fichiers|archivos|attach|anhang|media|voice|sticker|gif|upload/i.test(
			label,
		)
	}).length

	return iconScore >= 1 || labelScore >= 1
}

function isAttachmentPickerMenuItem(
	value: unknown,
): value is AttachmentPickerMenuItem {
	if (!value || typeof value !== 'object' || Array.isArray(value)) return false
	const item = value as AttachmentPickerMenuItem
	return (
		typeof item.label === 'string' &&
		typeof item.action === 'function' &&
		item.IconComponent != null &&
		(typeof item.IconComponent === 'function' ||
			typeof item.IconComponent === 'object')
	)
}

function isOurVoiceMessageMenuItem(value: unknown): boolean {
	if (!isAttachmentPickerMenuItem(value)) return false
	return normalizedLabel(value.label) === 'voice message'
}

function isFilePickerMenuItem(value: unknown): boolean {
	if (!isAttachmentPickerMenuItem(value)) return false
	const icon = iconComponentName(value.IconComponent)
	const label = normalizedLabel(value.label)
	return (
		/attachment|attach/i.test(icon) ||
		/^(files?|dateien|fichiers|archivos|anhang|attach files?)$/.test(label)
	)
}

function iconComponentName(value: unknown): string {
	if (typeof value === 'function') {
		const component = value as { displayName?: unknown; name?: unknown }
		return `${typeof component.displayName === 'string' ? component.displayName : ''} ${typeof component.name === 'string' ? component.name : ''}`.trim()
	}
	if (value && typeof value === 'object') {
		const component = value as {
			displayName?: unknown
			name?: unknown
			type?: { displayName?: unknown; name?: unknown } | null
			render?: { displayName?: unknown; name?: unknown } | null
		}
		return [
			component.displayName,
			component.name,
			component.type?.displayName,
			component.type?.name,
			component.render?.displayName,
			component.render?.name,
		]
			.filter((part): part is string => typeof part === 'string')
			.join(' ')
	}
	return ''
}

function normalizedLabel(value: unknown): string {
	return typeof value === 'string' ? value.trim().toLocaleLowerCase() : ''
}

function dismissProgressToast(): void {
	const id = activeProgressToastId
	activeProgressToastId = null
	if (!id) return
	try {
		getToastApi()?.close(id)
	} catch {}
}

function showStatusToast(
	key: string,
	content: string,
	variant: RosieToastVariant = 'default',
	duration = 3_200,
): void {
	try {
		const toasts = getToastApi()
		if (toasts) {
			toasts.show({ key, content, variant, duration })
			return
		}
		const discordVariant =
			variant === 'success' || variant === 'critical' ? variant : 'default'
		ToastActionCreators.open(key, {
			text: content,
			variant: discordVariant,
			duration,
		})
	} catch (error) {
		console.warn(
			'[CustomVoiceMessages] Could not show status toast',
			getErrorStack(error),
		)
	}
}

function showProgressToast({
	title,
	subtitle,
	variant = 'default',
	durationMs = 0,
	cancellable = false,
}: ProgressToastOptions): void {
	try {
		const toasts = getToastApi()
		if (toasts) {
			const icon =
				variant === 'default'
					? lookupGeneratedIconComponent('MicrophoneIcon')
					: undefined
			const input: RosieToastInput = {
				key: PROGRESS_TOAST_KEY,
				content: title,
				subtitle,
				variant,
				IconComponent: icon,
				duration: durationMs,
				onPress: cancellable ? () => promptCancelConversion() : undefined,
				closeOnPress: !cancellable,
			}

			if (activeProgressToastId) {
				const updated = toasts.update(activeProgressToastId, input)
				if (!updated) {
					activeProgressToastId = toasts.show(input)
				}
			} else {
				activeProgressToastId = toasts.show(input)
			}

			if (durationMs > 0) {
				activeProgressToastId = null
			}
			return
		}

		// Fallback if rosie.toast-api is temporarily unavailable.
		const discordVariant =
			variant === 'success' || variant === 'critical' ? variant : 'default'
		ToastActionCreators.open(PROGRESS_TOAST_KEY, {
			text: subtitle ? `${title} · ${subtitle}` : title,
			variant: discordVariant,
			duration: durationMs > 0 ? durationMs : 3_200,
		})
	} catch (error) {
		console.warn(
			'[CustomVoiceMessages] Could not update progress toast',
			getErrorStack(error),
		)
	}
}

function formatProgressToastText(text: string): string {
	if (text === 'Preparing audio for your voice message…')
		return 'Preparing voice message…'
	if (text === 'Audio prepared. Uploading voice message…')
		return 'Uploading voice message…'

	const progress = text.match(/^(.*?)\s*·\s*(\d{1,3})%$/)
	if (progress) {
		const [, rawStage, percent] = progress
		const stage = rawStage.trim()
		const label = /^uploading voice message$/i.test(stage)
			? 'Uploading'
			: shortConversionStage(stage)
		return `${label} · ${percent}%`
	}

	const stageOnly = text.match(/^(.*?)(?:\s*·\s*)?…$/)
	if (stageOnly) return `${shortConversionStage(stageOnly[1].trim())}…`

	return text
}

function shortConversionStage(stage: string): string {
	const normalized = stage.toLocaleLowerCase()
	if (normalized.includes('analyz')) return 'Analyzing waveform'
	if (
		normalized.includes('finaliz') ||
		normalized.includes('calculating') ||
		normalized.includes('ready')
	)
		return 'Finishing audio'
	if (
		normalized.includes('decoding') ||
		normalized.includes('encoding') ||
		normalized.includes('converting')
	)
		return 'Converting audio'
	if (normalized.includes('upload')) return 'Uploading voice message'
	if (
		normalized.includes('opening') ||
		normalized.includes('inspect') ||
		normalized.includes('starting') ||
		normalized.includes('prepar')
	)
		return 'Preparing audio'
	return stage
}

function formatAudioMetadata(audio: PickedAudio): string {
	const parts: string[] = []
	const formatLabel = formatAudioType(audio)
	if (formatLabel) parts.push(formatLabel)
	if (
		typeof audio.durationSecs === 'number' &&
		Number.isFinite(audio.durationSecs) &&
		audio.durationSecs > 0
	) {
		parts.push(formatDuration(audio.durationSecs))
	}
	if (
		typeof audio.sizeBytes === 'number' &&
		Number.isFinite(audio.sizeBytes) &&
		audio.sizeBytes > 0
	) {
		parts.push(formatBytes(audio.sizeBytes))
	}
	return parts.length > 0 ? parts.join(' · ') : 'Audio file'
}

function formatAudioType(audio: PickedAudio): string {
	if (audio.isCompatibleOpus) return 'Ogg Opus'
	const mime = audio.mimeType?.toLowerCase() ?? ''
	if (mime.includes('opus')) return 'Opus'
	if (mime.includes('mpeg') || mime.includes('mp3')) return 'MP3'
	if (mime.includes('mp4a') || mime.includes('aac')) return 'AAC'
	if (mime.includes('flac')) return 'FLAC'
	if (mime.includes('vorbis') || mime.includes('ogg')) return 'Ogg'
	if (mime.includes('raw') || mime.includes('wav')) return 'WAV'
	const ext = audio.displayName.split('.').pop()?.trim().toUpperCase()
	if (ext && ext.length <= 5 && ext !== audio.displayName.toUpperCase())
		return ext
	return 'Audio'
}

function formatDuration(seconds: number): string {
	const rounded = Math.max(1, Math.round(seconds))
	const mins = Math.floor(rounded / 60)
	const secs = rounded % 60
	return `${mins}:${secs.toString().padStart(2, '0')}`
}

function formatBytes(bytes: number): string {
	if (bytes < 1024) return `${Math.round(bytes)} B`
	if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(0)} KB`
	return `${(bytes / (1024 * 1024)).toFixed(1)} MB`
}

function isCancellationError(error: unknown): boolean {
	if (userCancelledConversion) return true
	const message = getErrorMessage(error).toLocaleLowerCase()
	return message.includes('cancelled') || message.includes('canceled')
}

function getErrorMessage(error: unknown): string {
	if (error instanceof Error && error.message) return error.message
	if (typeof error === 'string') return error
	return 'An unexpected error occurred.'
}

const useVoiceMessageModalStyles = proxify(() =>
	Design.createStyles({
		backdrop: {
			flex: 1,
			justifyContent: 'center',
			alignItems: 'center',
			paddingHorizontal: 18,
			paddingVertical: 28,
			backgroundColor: 'rgba(0, 0, 0, 0.58)',
		},
		panel: {
			width: '100%',
			maxWidth: 460,
			maxHeight: '88%',
			borderRadius: 22,
			overflow: 'hidden',
			backgroundColor: Tokens.default.colors.BACKGROUND_BASE_LOW,
			borderWidth: 1,
			borderColor: Tokens.default.colors.BORDER_SUBTLE,
			elevation: 18,
			shadowColor: '#000000',
			shadowOffset: { width: 0, height: 10 },
			shadowOpacity: 0.24,
			shadowRadius: 24,
		},
		accentBar: {
			height: 3,
			backgroundColor: Tokens.default.colors.BACKGROUND_BRAND,
		},
		panelContent: {
			padding: 22,
			gap: 20,
		},
		headerRow: {
			flexDirection: 'row',
			alignItems: 'center',
			gap: 14,
		},
		iconTile: {
			width: 50,
			height: 50,
			flexShrink: 0,
			borderRadius: 16,
			alignItems: 'center',
			justifyContent: 'center',
			backgroundColor: Tokens.default.colors.BACKGROUND_SURFACE_HIGHEST,
			borderWidth: 1,
			borderColor: Tokens.default.colors.BORDER_SUBTLE,
		},
		musicGlyph: {
			fontSize: 26,
			lineHeight: 31,
		},
		fileGlyph: {
			fontSize: 22,
			lineHeight: 26,
		},
		headerCopy: {
			flex: 1,
			gap: 5,
		},
		fileCard: {
			flexDirection: 'row',
			alignItems: 'center',
			gap: 12,
			padding: 14,
			borderRadius: 15,
			backgroundColor: Tokens.default.colors.BACKGROUND_SURFACE_HIGHEST,
			borderWidth: 1,
			borderColor: Tokens.default.colors.BORDER_SUBTLE,
		},
		fileCardPressed: {
			opacity: 0.82,
		},
		fileIconTile: {
			width: 42,
			height: 42,
			flexShrink: 0,
			borderRadius: 12,
			alignItems: 'center',
			justifyContent: 'center',
			backgroundColor: Tokens.default.colors.BACKGROUND_BASE_LOW,
		},
		fileCopy: {
			flex: 1,
			gap: 4,
		},
		changePill: {
			paddingHorizontal: 10,
			paddingVertical: 5,
			borderRadius: 999,
			backgroundColor: Tokens.default.colors.BACKGROUND_BASE_LOW,
			borderWidth: 1,
			borderColor: Tokens.default.colors.BORDER_SUBTLE,
		},
		infoRow: {
			flexDirection: 'row',
			alignItems: 'center',
			gap: 9,
		},
		infoDot: {
			width: 6,
			height: 6,
			borderRadius: 3,
			backgroundColor: Tokens.default.colors.BACKGROUND_BRAND,
		},
		infoDotError: {
			backgroundColor: Tokens.default.colors.TEXT_FEEDBACK_CRITICAL,
		},
		infoText: {
			flex: 1,
		},
		actions: {
			flexDirection: 'row',
			gap: 10,
			alignItems: 'center',
			marginTop: 2,
		},
		actionsStacked: {
			flexDirection: 'column-reverse',
			alignItems: 'stretch',
		},
		actionButton: {
			flex: 1,
			minWidth: 0,
		},
		actionButtonStacked: {
			width: '100%',
		},
	}),
)
