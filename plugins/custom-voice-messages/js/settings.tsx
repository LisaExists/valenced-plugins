import Page from '@valenced/components/Page'
import TableRowAssetIcon from '@valenced/components/TableRowAssetIcon'
import { Design } from '@valenced/discord/design'
import { normalizeSettings } from './shared'
import type { PluginSettingsComponent } from '@valenced/plugins/types'
import type { ComponentProps } from 'react'
import type { BitrateKbps, CustomVoiceMessagesSettings } from './shared'

type SettingComponentProps = ComponentProps<
	PluginSettingsComponent<{ jsonStorage: CustomVoiceMessagesSettings }>
>

export default function SettingsComponent({
	api: { jsonStorage: storage },
}: SettingComponentProps) {
	const {
		Stack,
		TableRadioGroup,
		TableRadioRow,
		TableRowGroup,
		TableSwitchRow,
		Text,
	} = Design
	const settings = normalizeSettings(storage.use())

	return (
		<Page>
			<Stack spacing={24}>
				<TableRowGroup title="Workflow">
					<TableSwitchRow
						icon={<TableRowAssetIcon name="MicrophoneIcon" />}
						label="Skip confirmation dialog"
						subLabel="Start converting and sending immediately after picking an audio file."
						value={settings.skipConfirmation}
						onValueChange={skipConfirmation =>
							void storage.set({ ...settings, skipConfirmation })
						}
					/>
				</TableRowGroup>

				<TableRadioGroup<BitrateKbps>
					title="Audio Quality"
					description="Applies when transcoding non-Opus audio. Mono 48 kHz Ogg Opus files are sent without re-encoding."
					value={settings.bitrateKbps}
					onChange={bitrateKbps =>
						void storage.set({ ...settings, bitrateKbps })
					}
				>
					<TableRadioRow
						label="Standard (32 kbps)"
						subLabel="Discord's default voice message bitrate. Smallest files."
						value={32}
					/>
					<TableRadioRow
						label="Balanced (48 kbps)"
						subLabel="Clearer speech and audio clips with modest file size."
						value={48}
					/>
					<TableRadioRow
						label="High (64 kbps)"
						subLabel="Best quality for music and sound effects."
						value={64}
					/>
				</TableRadioGroup>

				<Stack spacing={8} style={{ paddingHorizontal: 16 }}>
					<Text color="text-default" variant="body-md/medium">
						How to use
					</Text>
					<Text color="text-muted" variant="body-sm/normal">
						Open the + menu in any chat and choose Voice Message. Conversion and
						upload run in the background, and you can tap the progress toast (or
						Voice Message again) while converting to cancel.
					</Text>
					<Text color="text-muted" variant="body-xs/normal">
						Supports audio up to Discord's 20-minute voice message limit. Input
						format support depends on your Android device's media decoders.
					</Text>
				</Stack>
			</Stack>
		</Page>
	)
}
